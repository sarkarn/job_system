package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.config.KheyaConfig;
import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.error.GroupBusyException;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.core.error.JobAlreadyRunningException;
import io.github.sarkarn.kheya.core.error.JobInactiveException;
import io.github.sarkarn.kheya.core.error.JobNotFoundException;
import io.github.sarkarn.kheya.core.error.RunNotCancellableException;
import io.github.sarkarn.kheya.core.error.RunNotFoundException;
import io.github.sarkarn.kheya.core.error.RunNotResumableException;
import io.github.sarkarn.kheya.core.error.RunNotReplayableException;
import io.github.sarkarn.kheya.service.WriteLogService;
import io.github.sarkarn.kheya.core.error.RunRejectedException;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.core.retry.Sleeper;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import io.github.sarkarn.kheya.service.PauseService;
import io.github.sarkarn.kheya.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Entry point for starting, resuming and cancelling runs. A run is recorded and its job claimed
 * on the caller's thread, then it runs on the bounded run pool; a job runs once at a time.
 */
@Slf4j
@Service
public class JobRunner {

    /**
     * A run that has been recorded and handed to the run pool, or queued behind its job's run in
     * progress ({@code queued}). A queued run's completion is known only if this node starts it.
     */
    public record StartedRun(Long runId, Future<JobInstance> completion, boolean queued) {

        public StartedRun(Long runId, Future<JobInstance> completion) {
            this(runId, completion, false);
        }
    }

    /** Completions of runs queued here, for {@link #await}; completed when this node runs them. */
    private final Map<Long, CompletableFuture<JobInstance>> queuedCompletions = new ConcurrentHashMap<>();
    private volatile boolean stopping;
    private final PauseService pauses;

    private final List<JobCatalog> catalogs;
    private volatile Map<String, JobFactory> factories;
    private final DefinitionSnapshots snapshots;
    private final ApplicationEventPublisher events;
    private final WriteLogService writeLog;
    private final AsyncTaskExecutor runExecutor;
    private final AbandonedRuns abandonedRuns;
    private final JobExecutor.Dependencies executorDependencies;

    public JobRunner(List<JobCatalog> catalogs,
                     JobInstanceService jobInstanceService,
                     JobTaskInstanceService jobTaskInstanceService,
                     @Qualifier(KheyaConfig.TASK_EXECUTOR) AsyncTaskExecutor taskExecutor,
                     @Qualifier(KheyaConfig.RUN_EXECUTOR) AsyncTaskExecutor runExecutor,
                     RetryPolicy defaultRetryPolicy,
                     Sleeper sleeper,
                     KheyaProperties properties,
                     ActiveRuns activeRuns,
                     AbandonedRuns abandonedRuns,
                     ObjectProvider<RunListener> listeners,
                     DefinitionSnapshots snapshots,
                     ApplicationEventPublisher events,
                     WriteLogService writeLog,
                     PauseService pauses) {
        this.writeLog = writeLog;
        this.pauses = pauses;
        this.catalogs = List.copyOf(catalogs);
        this.factories = index(catalogs.stream().map(JobCatalog::jobFactories).toList());
        this.snapshots = snapshots;
        this.events = events;
        this.runExecutor = runExecutor;
        this.abandonedRuns = abandonedRuns;
        this.executorDependencies = new JobExecutor.Dependencies(taskExecutor, defaultRetryPolicy, sleeper,
                properties.environment(), jobInstanceService, jobTaskInstanceService, activeRuns,
                listeners.orderedStream().toList(), this::startQueued);
    }

    /** No queued run is started while the application stops; they start after the next startup. */
    @EventListener(ContextClosedEvent.class)
    void stopping() {
        stopping = true;
    }

    /** Each group's maxConcurrent, for the groups that have one, as the current definitions say. */
    public Map<String, Integer> groupCaps() {
        Map<String, Integer> caps = new java.util.HashMap<>();
        for (JobFactory job : factories.values()) {
            io.github.sarkarn.kheya.core.JobGroup group = job.group();
            if (group != null && group.cap() > 0) {
                caps.put(group.name(), group.cap());
            }
        }
        return caps;
    }

    private static Map<String, JobFactory> index(List<? extends Collection<JobFactory>> catalogJobs) {
        Stream<JobFactory> all = catalogJobs.stream().flatMap(Collection::stream);
        return Map.copyOf(all.collect(Collectors.toMap(JobFactory::jobName, Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException("Two job factories use the job name '" + a.jobName() + "': "
                            + a.getClass().getName() + " and " + b.getClass().getName());
                })));
    }

    /**
     * Reads the job definitions of every catalog again and starts using them, all or nothing.
     * Runs in progress finish with the definition they started with.
     *
     * @throws io.github.sarkarn.kheya.definition.DefinitionException if a definition is invalid
     * @throws IllegalStateException if two jobs would share a code
     */
    public synchronized JobsReloadedEvent reload() {
        List<Collection<JobFactory>> loaded = catalogs.stream().map(JobCatalog::load).toList();
        Map<String, JobFactory> next = index(loaded);
        Map<String, JobFactory> previous = factories;
        for (int i = 0; i < catalogs.size(); i++) {
            catalogs.get(i).replace(loaded.get(i));
        }
        factories = next;

        List<String> added = next.keySet().stream().filter(code -> !previous.containsKey(code)).sorted().toList();
        List<String> removed = previous.keySet().stream().filter(code -> !next.containsKey(code)).sorted().toList();
        List<String> changed = next.keySet().stream()
                .filter(previous::containsKey)
                .filter(code -> !java.util.Objects.equals(DefinitionSnapshots.hash(previous.get(code)),
                        DefinitionSnapshots.hash(next.get(code))))
                .sorted().toList();
        JobsReloadedEvent event = new JobsReloadedEvent(added, removed, changed);
        events.publishEvent(event);
        return event;
    }

    public Collection<JobFactory> jobFactories() {
        return factories.values();
    }

    public Optional<JobFactory> jobFactory(String jobName) {
        return Optional.ofNullable(factories.get(jobName));
    }

    /**
     * Records a run of the job and starts it on the run pool. If the job is running and queues
     * starts ({@code "onOverlap": "queue"}), the run is recorded QUEUED instead; it starts when the
     * job is free. Only runs without options (dry run, watermark, resume, replay) are queued.
     *
     * @throws JobNotFoundException       if no job has this code
     * @throws JobInactiveException       if the job is switched off
     * @throws InvalidRunRequestException if the job does not support the options
     * @throws JobAlreadyRunningException if the job has a run in progress and the run cannot queue
     * @throws RunRejectedException       if too many runs are waiting to start; the run is recorded FAILED
     */
    public StartedRun start(String jobName, RunTrigger trigger, RunOptions options) {
        return start(jobName, trigger, options, RunOrigin.NONE);
    }

    /** As {@link #start(String, RunTrigger, RunOptions)}, recording what the run is for. */
    public StartedRun start(String jobName, RunTrigger trigger, RunOptions options, RunOrigin origin) {
        JobFactory factory = factories.get(jobName);
        if (factory == null) {
            throw new JobNotFoundException(jobName);
        }
        if (!factory.enabled()) {
            throw JobInactiveException.of(factory);
        }
        factory.checkOptions(options);
        options = options.withParameters(factory.parameters().resolve(options.parameters()));

        JobExecutor executor = new JobExecutor(jobName, factory, trigger, options, origin, executorDependencies);
        executor.definitionHash(snapshots.record(factory));
        int queueCapacity = options.isDefault() ? factory.runPolicy().queueCapacity() : 0;
        RunControl control = executor.begin(queueCapacity);
        if (control == null) {
            Long runId = executor.runId();
            return new StartedRun(runId, queuedCompletions.computeIfAbsent(runId, id -> new CompletableFuture<>()), true);
        }
        try {
            return new StartedRun(control.runId(), runExecutor.submit(executor::proceed));
        } catch (TaskRejectedException ex) {
            String reason = "Too many runs are waiting to start; try again later";
            executor.abandon(reason);
            throw new RunRejectedException(reason);
        }
    }

    /**
     * Starts a run that nobody asked for directly: a schedule slot, a catch-up or a chain. Never
     * throws. A start that cannot happen is logged and reported to the run listeners
     * ({@link RunListener#launchFailed}), except a refusal because the job is running, when
     * {@code refusalIsFailure} is false: a schedule that finds its job still running skips the slot.
     * A paused job (or a paused scheduler) is not started: a schedule slot or catch-up is skipped,
     * a chain is a launch failure.
     */
    public Optional<StartedRun> startAutomatically(String jobName, RunTrigger trigger, RunOrigin origin,
                                                   boolean refusalIsFailure) {
        return startAutomatically(jobName, trigger, origin, null, refusalIsFailure);
    }

    /** As {@link #startAutomatically(String, RunTrigger, RunOrigin, boolean)}, with parameters (chains). */
    public Optional<StartedRun> startAutomatically(String jobName, RunTrigger trigger, RunOrigin origin,
                                                   Map<String, Object> parameters, boolean refusalIsFailure) {
        try {
            Optional<PauseService.Pause> pause = pauses.pauseOf(jobName);
            if (pause.isPresent()) {
                String why = (pause.get().jobName() == null ? "the scheduler is paused" : "job '" + jobName + "' is paused")
                        + " (by " + pause.get().pausedBy()
                        + (pause.get().reason() == null ? "" : ": " + pause.get().reason()) + ")";
                if (trigger == RunTrigger.CHAIN) {
                    launchFailed(jobName, trigger, "Not started: " + why);
                } else {
                    log.info("Skipped the {} run of job '{}': {}", trigger, jobName, why);
                }
                return Optional.empty();
            }
            StartedRun run = start(jobName, trigger, RunOptions.parameters(parameters), origin);
            log.info("{} {} run {} of job '{}'", trigger, run.queued() ? "queued" : "started", run.runId(), jobName);
            return Optional.of(run);
        } catch (JobAlreadyRunningException | GroupBusyException ex) {
            if (refusalIsFailure) {
                launchFailed(jobName, trigger, ex.getMessage());
            } else {
                log.warn("Skipped the {} run of job '{}': {}", trigger, jobName, ex.getMessage());
            }
        } catch (JobNotFoundException | JobInactiveException | RunRejectedException | InvalidRunRequestException ex) {
            launchFailed(jobName, trigger, ex.getMessage());
        } catch (RuntimeException ex) {
            log.error("The {} run of job '{}' could not start", trigger, jobName, ex);
            launchFailed(jobName, trigger, ErrorMessages.describe(ex));
        }
        return Optional.empty();
    }

    private void launchFailed(String jobName, RunTrigger trigger, String reason) {
        log.warn("The {} run of job '{}' could not start: {}", trigger, jobName, reason);
        JobFactory job = factories.get(jobName);
        for (RunListener listener : executorDependencies.listeners()) {
            try {
                listener.launchFailed(jobName, job, trigger, reason);
            } catch (RuntimeException ex) {
                log.warn("Run listener {} failed", listener.getClass().getName(), ex);
            }
        }
    }

    /**
     * Starts a QUEUED run that holds its job's claim, on this node. Does nothing if the run is no
     * longer queued or another node started it. A run whose job has gone or been switched off
     * ends FAILED, and the job passes to the next queued run. Called when a run ends and hands its
     * job on, and by the stale-run sweeper for queued runs nobody started (their node stopped).
     */
    public void startQueued(long runId) {
        if (stopping) {
            log.info("Queued run {} is left to start after the next startup: the application is stopping", runId);
            return;
        }
        JobInstanceService runs = executorDependencies.jobInstanceService();
        JobInstance run = runs.findById(runId).orElse(null);
        if (run == null || run.getStatus() != RunStatus.QUEUED) {
            return;
        }
        String jobName = run.getJobName();
        JobFactory factory = factories.get(jobName);
        if (factory == null || !factory.enabled()) {
            String reason = factory == null ? "Job '" + jobName + "' is no longer defined"
                    : JobInactiveException.of(factory).getMessage();
            JobInstanceService.QueuedEnd end = runs.endQueued(runId, RunStatus.FAILED, reason);
            if (end.ended()) {
                completeQueued(runId);
                launchFailed(jobName, run.getTriggerSource(), "Queued run " + runId + " could not start: " + reason);
                if (end.nextRunId() != null) {
                    startQueued(end.nextRunId());
                }
            }
            return;
        }
        // Its parameters were checked when it was queued, and are stored on it.
        JobExecutor executor = new JobExecutor(jobName, factory, run.getTriggerSource(),
                RunOptions.parameters(storedParameters(run)), new RunOrigin(run.getTriggeredByRunId(), run.getScheduledFor()), executorDependencies);
        executor.definitionHash(snapshots.record(factory));
        if (executor.adopt(runId) == null) {
            return;
        }
        try {
            runExecutor.submitCompletable(executor::proceed).whenComplete((finished, error) -> {
                CompletableFuture<JobInstance> waiting = queuedCompletions.remove(runId);
                if (waiting != null) {
                    if (error != null) {
                        waiting.completeExceptionally(error);
                    } else {
                        waiting.complete(finished);
                    }
                }
            });
        } catch (TaskRejectedException ex) {
            executor.abandon("Too many runs are waiting to start");
            completeQueued(runId);
        }
    }

    /**
     * Completes the waits for runs queued here that have ended elsewhere: another node started
     * them, or they were cancelled there. Called by the stale-run sweeper on every node.
     */
    public void settleQueuedCompletions() {
        for (Long runId : List.copyOf(queuedCompletions.keySet())) {
            JobInstance run = executorDependencies.jobInstanceService().findById(runId).orElse(null);
            boolean runningHere = executorDependencies.activeRuns().get(runId).isPresent();
            if (run == null || (run.getStatus().finished() && !runningHere)) {
                completeQueued(runId);
            }
        }
    }

    /** The parameters stored on a run, to start a resume or replay of it with; null for none. */
    private static Map<String, Object> storedParameters(JobInstance run) {
        Map<String, Object> stored = RunParameters.read(run.getParameters());
        return stored.isEmpty() ? null : stored;
    }

    /** A queued run ended without running here: whoever waits for it gets its final state. */
    private void completeQueued(Long runId) {
        CompletableFuture<JobInstance> waiting = queuedCompletions.remove(runId);
        if (waiting != null) {
            waiting.complete(executorDependencies.jobInstanceService().findById(runId).orElse(null));
        }
    }

    /** Runs the job and waits for it: SUCCEEDED, PARTIAL, FAILED or CANCELLED. See {@link #start}. */
    public JobInstance run(String jobName, RunTrigger trigger) {
        return run(jobName, trigger, RunOptions.NONE);
    }

    /** Runs the job with these options and waits for it. See {@link #start}. */
    public JobInstance run(String jobName, RunTrigger trigger, RunOptions options) {
        return await(start(jobName, trigger, options));
    }

    /** Waits for a started run to end. */
    public static JobInstance await(StartedRun run) {
        try {
            return run.completion().get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for run " + run.runId(), ex);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (ex.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(ex.getCause());
        }
    }

    /**
     * Starts a new run that carries on from where a run stopped. Only the job's latest run can be
     * resumed, and only if it FAILED or was CANCELLED, or if it is still marked RUNNING but is not
     * running in this application (it was stopped or crashed); such a run is marked FAILED first.
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotResumableException   if the run is not in a state to be resumed
     * @throws InvalidRunRequestException if the job cannot resume runs
     */
    public StartedRun resume(Long runId) {
        JobInstanceService runs = executorDependencies.jobInstanceService();
        JobInstance stopped = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        if (stopped.isDryRun()) {
            throw new RunNotResumableException(runId, "it was a dry run");
        }
        if (stopped.getReplayOfId() != null) {
            throw new RunNotResumableException(runId, "it was a replay; replay run " + stopped.getReplayOfId()
                    + " again instead");
        }
        if (stopped.getNodeId() == null && stopped.getStatus().finished()) {
            throw new RunNotResumableException(runId, "it never started; start the job instead");
        }
        boolean mayBeAbandoned = abandonedRuns.mayBeAbandoned(stopped);
        if (stopped.getStatus() != RunStatus.FAILED && stopped.getStatus() != RunStatus.CANCELLED && !mayBeAbandoned) {
            throw new RunNotResumableException(runId, "its status is " + stopped.getStatus());
        }
        Long latest = runs.findLatestRun(stopped.getJobName()).map(JobInstance::getId).orElse(runId);
        if (!latest.equals(runId)) {
            throw new RunNotResumableException(runId, "the job has run again since (run " + latest + ")");
        }

        if (mayBeAbandoned && !abandonedRuns.close(stopped)) {
            RunStatus status = runs.findById(runId).map(JobInstance::getStatus).orElse(RunStatus.RUNNING);
            throw new RunNotResumableException(runId, status == RunStatus.RUNNING
                    ? "it is still running on node " + stopped.getNodeId()
                    : "its status is " + status);
        }
        List<JobTaskInstance> tasks = executorDependencies.jobTaskInstanceService().findByJobInstanceId(runId);
        String checkpoint = tasks.size() == 1 ? tasks.getFirst().getCheckpoint() : null;
        return start(stopped.getJobName(), RunTrigger.RESUME, RunOptions.resume(new ResumePoint(runId, checkpoint))
                .withParameters(storedParameters(stopped)));
    }

    /**
     * Starts a run that processes again the failed records of a finished run, through the job's
     * current transform and destination; the source is not read. Only records logged with their
     * source record ({@code tracking.logPayloads: true}) can be replayed. A replay never moves the
     * watermark. Replaying twice writes the records twice, so use an idempotent destination (upsert).
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotReplayableException  if the run is in progress, a dry run, or logged no replayable records
     * @throws InvalidRunRequestException if the job cannot replay records
     */
    public StartedRun replay(Long runId) {
        JobInstance original = executorDependencies.jobInstanceService().findById(runId)
                .orElseThrow(() -> new RunNotFoundException(runId));
        if (!original.getStatus().finished()) {
            throw new RunNotReplayableException(runId, "it has not finished");
        }
        if (original.isDryRun()) {
            throw new RunNotReplayableException(runId, "it was a dry run, which logs nothing");
        }
        if (writeLog.replayableCount(runId) == 0) {
            throw new RunNotReplayableException(runId, writeLog.failureCount(runId) == 0
                    ? "it logged no failed records"
                    : "its failed records were logged without their data (set tracking.logPayloads: true)");
        }
        return start(original.getJobName(), RunTrigger.REPLAY, RunOptions.replay(runId)
                .withParameters(storedParameters(original)));
    }

    /**
     * Asks a run in progress to stop. It ends CANCELLED once its tasks have stopped. A run on
     * another node gets the request with that node's next heartbeat
     * ({@code kheya.runs.heartbeat-interval}).
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotCancellableException if the run has ended
     */
    public void cancel(Long runId, String reason) {
        Optional<RunControl> control = executorDependencies.activeRuns().get(runId);
        if (control.isPresent()) {
            control.get().cancel(reason);
            return;
        }
        JobInstanceService runs = executorDependencies.jobInstanceService();
        JobInstance run = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        if (run.getStatus() == RunStatus.QUEUED) {
            JobInstanceService.QueuedEnd end = runs.endQueued(runId, RunStatus.CANCELLED, reason);
            if (end.ended()) {
                log.info("Queued run {} of job '{}' cancelled before it started", runId, run.getJobName());
                completeQueued(runId);
                if (end.nextRunId() != null) {
                    startQueued(end.nextRunId());
                }
                return;
            }
            // It left the queue meanwhile: cancel it as a running run.
            control = executorDependencies.activeRuns().get(runId);
            if (control.isPresent()) {
                control.get().cancel(reason);
                return;
            }
            run = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        }
        if (abandonedRuns.mayBeAbandoned(run) && abandonedRuns.close(run)) {
            // Its node stopped: nothing would pick the request up.
            throw new RunNotCancellableException(runId, "it had stopped without finishing; it is now marked FAILED");
        }
        if (run.getStatus().finished() || !runs.requestCancel(runId, reason)) {
            RunStatus status = runs.findById(runId).map(JobInstance::getStatus).orElse(run.getStatus());
            throw new RunNotCancellableException(runId, "it has already ended " + status);
        }
    }

    /** The runs in progress in this application. */
    ActiveRuns activeRuns() {
        return executorDependencies.activeRuns();
    }
}
