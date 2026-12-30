package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.core.retry.Sleeper;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import io.github.sarkarn.kheya.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.task.AsyncTaskExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Runs one instance of a job. {@link #begin()} records the run and claims the job (at most one
 * run per job); {@link #proceed()} then runs the pre-execute callback and all tasks in parallel on
 * the task pool, waits for every one of them, and records the outcome (see {@link JobOutcome}).
 * The two halves usually run on different threads: the caller's, then a run pool thread.
 */
@Slf4j
public class JobExecutor {

    /** MDC keys set while a run's threads work for it; the log pattern prints them. */
    public static final String MDC_JOB = "jobName";
    public static final String MDC_RUN = "runId";

    static final String SHUTTING_DOWN = "The application is shutting down";

    /** How long a cancelled run waits for its tasks to stop before it gives up on them. */
    private static final Duration STOP_WAIT = Duration.ofSeconds(30);

    /**
     * What every job execution needs, shared across runs.
     *
     * @param startQueued starts a queued run that was just handed its job's claim
     */
    record Dependencies(AsyncTaskExecutor taskExecutor,
                        RetryPolicy defaultRetryPolicy,
                        Sleeper sleeper,
                        String environment,
                        JobInstanceService jobInstanceService,
                        JobTaskInstanceService jobTaskInstanceService,
                        ActiveRuns activeRuns,
                        List<RunListener> listeners,
                        LongConsumer startQueued) {

        Dependencies(AsyncTaskExecutor taskExecutor, RetryPolicy defaultRetryPolicy, Sleeper sleeper,
                     String environment, JobInstanceService jobInstanceService,
                     JobTaskInstanceService jobTaskInstanceService, ActiveRuns activeRuns,
                     List<RunListener> listeners) {
            this(taskExecutor, defaultRetryPolicy, sleeper, environment, jobInstanceService, jobTaskInstanceService,
                    activeRuns, listeners, runId -> { });
        }
    }

    private final String jobName;
    private final JobFactory jobFactory;
    private final RunTrigger trigger;
    private final RunOptions options;
    private final RunOrigin origin;
    private final Dependencies deps;
    private JobInstance jobInstance = new JobInstance();
    private JobInstanceLifeCycleCallback lifeCycle;
    private RunControl control;
    private String definitionHash;
    /** The queued run this run's end handed the job to. */
    private Long handedTo;
    /** What the run's tasks output; saved with the run's end. */
    private final RunOutputs outputs = new RunOutputs();

    JobExecutor(String jobName, JobFactory jobFactory, RunTrigger trigger, RunOptions options, Dependencies deps) {
        this(jobName, jobFactory, trigger, options, RunOrigin.NONE, deps);
    }

    JobExecutor(String jobName, JobFactory jobFactory, RunTrigger trigger, RunOptions options, RunOrigin origin,
                Dependencies deps) {
        this.jobName = jobName;
        this.jobFactory = jobFactory;
        this.trigger = trigger;
        this.options = options;
        this.origin = origin;
        this.deps = deps;
        this.lifeCycle = new JobInstanceLifeCycleCallback(jobInstance, deps.jobInstanceService());
    }

    /** The snapshot of the definition this run uses (see {@link DefinitionSnapshots}). */
    void definitionHash(String hash) {
        this.definitionHash = hash;
    }

    /** Runs the job to completion on the calling thread and returns the finished job instance. */
    public JobInstance execute() {
        begin();
        return proceed();
    }

    /**
     * Records the run as RUNNING and claims the job.
     *
     * @return the run's control, already in {@link ActiveRuns}
     * @throws io.github.sarkarn.kheya.core.error.JobAlreadyRunningException if the job has a run in progress
     */
    RunControl begin() {
        RunControl started = begin(0);
        if (started == null) {
            throw new IllegalStateException("A run that cannot queue was queued");
        }
        return started;
    }

    /** The run's id once {@link #begin} has recorded it (also when it was queued). */
    Long runId() {
        return jobInstance.getId();
    }

    /**
     * Records the run as RUNNING and claims the job, or records it QUEUED if the job is running and
     * up to {@code queueCapacity} runs may wait.
     *
     * @return the run's control, already in {@link ActiveRuns}; {@code null} if the run was queued
     * @throws io.github.sarkarn.kheya.core.error.JobAlreadyRunningException if the job has a run in progress
     *         and the run cannot queue
     */
    RunControl begin(int queueCapacity) {
        jobInstance.setJobName(jobName);
        jobInstance.setScheduledFor(origin.scheduledFor());
        jobInstance.setTriggeredByRunId(origin.triggeredByRunId());
        jobInstance.setStartedBy(startedBy());
        jobInstance.setRequestKey(origin.requestKey());
        jobInstance.setParameters(RunParameters.write(options.parameters()));
        JobGroup group = jobFactory.group();
        jobInstance.setGroupName(group == null ? null : group.name());
        jobInstance.setTriggerSource(trigger);
        jobInstance.setEnvironment(deps.environment());
        jobInstance.setDryRun(options.dryRun());
        jobInstance.setResumedFromId(options.resumeFrom() == null ? null : options.resumeFrom().runId());
        jobInstance.setReplayOfId(options.replayOf());
        jobInstance.setDefinitionHash(definitionHash);
        jobInstance.setNodeId(deps.activeRuns().nodeId());
        try {
            // Registered before the row commits, so a committed RUNNING row that is not in
            // ActiveRuns always belongs to an application that stopped.
            boolean started = lifeCycle.onStart(queueCapacity, group == null ? 0 : group.cap(), id -> {
                control = newControl(id);
                deps.activeRuns().add(control);
            });
            return started ? control : null;
        } catch (RuntimeException ex) {
            if (control != null) {
                deps.activeRuns().remove(control.runId());
                control = null;
            }
            throw ex;
        }
    }

    /**
     * Starts a QUEUED run that holds its job's claim: marks it RUNNING on this node.
     *
     * @return the run's control, already in {@link ActiveRuns}; {@code null} if another node started it
     */
    RunControl adopt(Long runId) {
        try {
            JobInstance claimed = deps.jobInstanceService().claimQueued(runId, deps.activeRuns().nodeId(),
                    definitionHash, id -> {
                        control = newControl(id);
                        deps.activeRuns().add(control);
                    }).orElse(null);
            if (claimed == null) {
                return null;
            }
            jobInstance = claimed;
            lifeCycle = new JobInstanceLifeCycleCallback(jobInstance, deps.jobInstanceService());
            log.info("Started queued job instance {} (job '{}', trigger {})", runId, jobName, jobInstance.getTriggerSource());
            return control;
        } catch (RuntimeException ex) {
            if (control != null) {
                deps.activeRuns().remove(control.runId());
                control = null;
            }
            throw ex;
        }
    }

    /** Who starts the run: the scheduler, the run whose end chains to it, or the API key of the request. */
    private String startedBy() {
        return switch (trigger) {
            case SCHEDULE, CATCH_UP -> "scheduler";
            case CHAIN -> origin.triggeredByRunId() == null ? null : "run " + origin.triggeredByRunId();
            default -> io.github.sarkarn.kheya.security.Actors.current().orElse(null);
        };
    }

    private RunControl newControl(Long id) {
        return new RunControl(id, jobName, jobFactory.runPolicy().timeout());
    }

    /** The run could not be started after {@link #begin()}: records it FAILED and releases the job. */
    void abandon(String reason) {
        JobOutcome outcome = new JobOutcome();
        outcome.jobFailed(reason, null);
        try {
            handedTo = finish(outcome);
        } finally {
            deps.activeRuns().remove(control.runId());
        }
        startNext();
    }

    /** Starts the queued run this run's end handed the job to, if any. */
    private void startNext() {
        Long next = handedTo;
        handedTo = null;
        if (next == null) {
            return;
        }
        try {
            deps.startQueued().accept(next);
        } catch (RuntimeException ex) {
            // It holds the claim, so the stale-run sweeper starts it.
            log.warn("Could not start queued run {} of job '{}' yet: {}", next, jobName, ex.toString());
        }
    }

    /** Runs the job begun by {@link #begin()} and returns the finished job instance. */
    JobInstance proceed() {
        boolean entered = control.enter();
        MDC.put(MDC_JOB, jobName);
        MDC.put(MDC_RUN, String.valueOf(control.runId()));
        try {
            notifyListeners(listener -> listener.runStarted(jobFactory, jobInstance));
            try {
                run();
            } finally {
                deps.activeRuns().remove(control.runId());
            }
            notifyListeners(listener -> listener.runFinished(jobFactory, jobInstance));
            return jobInstance;
        } finally {
            startNext(); // also after an Error, which ended the run and handed its job on
            MDC.remove(MDC_JOB);
            MDC.remove(MDC_RUN);
            if (entered) {
                control.exit();
            }
        }
    }

    private void run() {
        JobOutcome outcome = new JobOutcome();
        try {
            runTasks(outcome);
        } catch (InterruptedException ex) {
            control.cancel(SHUTTING_DOWN);
        } catch (Exception ex) {
            outcome.jobFailed(ErrorMessages.describe(ex), ex);
        } catch (Error err) {
            outcome.jobFailed(ErrorMessages.describe(err), err);
            handedTo = finish(outcome);
            throw err;
        }
        if (control.isCancelled()) {
            outcome.cancelled(control.cancelReason());
        }
        Thread.interrupted(); // a late cancel must not break saving the run's end
        handedTo = finish(outcome);
    }

    /** Saves the run's end, with its outputs. @return the queued run the job was handed to */
    private Long finish(JobOutcome outcome) {
        jobInstance.setOutputs(outputs.toJson());
        return lifeCycle.onFinish(outcome).orElse(null);
    }

    private void runTasks(JobOutcome outcome) throws Exception {
        JobInstancePreExecuteCallback preExecuteCallback = jobFactory.preExecuteCallback();
        if (preExecuteCallback != null) {
            preExecuteCallback.beforeStart();
        }
        if (control.isCancelled()) {
            return;
        }

        RetryPolicy jobPolicy = jobFactory.retryPolicy();
        RetryPolicy retryPolicy = jobPolicy != null ? jobPolicy : deps.defaultRetryPolicy();
        Consumer<Exception> onRetry = error -> notifyListeners(listener -> listener.retrying(jobName, error));
        List<Task> tasks = jobFactory.createTasks(new RunContext(control.runId(), jobName, options,
                jobInstance.getScheduledFor(), outputs));
        List<JobTaskExecutor> runners = new ArrayList<>(tasks.size());
        List<Future<JobTaskResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (Task task : tasks) {
                task.setRunOutputs(outputs);
                JobTaskExecutor taskRunner = new JobTaskExecutor(task, control, retryPolicy,
                        deps.sleeper(), onRetry, deps.jobTaskInstanceService());
                runners.add(taskRunner);
                futures.add(deps.taskExecutor().submit(taskRunner));
            }
            long stopBy = 0;
            for (int i = 0; i < futures.size(); i++) {
                Future<JobTaskResult> future = futures.get(i);
                while (true) {
                    try {
                        if (stopBy == 0) {
                            outcome.taskSucceeded(future.get());
                        } else {
                            outcome.taskSucceeded(future.get(Math.max(0, stopBy - System.nanoTime()), TimeUnit.NANOSECONDS));
                        }
                        break;
                    } catch (ExecutionException ex) {
                        outcome.taskFailed(ex.getCause(), runners.get(i).recorded());
                        break;
                    } catch (CancellationException | TimeoutException ex) {
                        outcome.taskFailed(new CancellationException("The task did not stop in time"),
                                runners.get(i).recorded());
                        break;
                    } catch (InterruptedException ex) {
                        // Cancelled (the cancel interrupts this thread too) or shutting down: the
                        // tasks are interrupted as well; give them a little time to record their end.
                        control.cancel(SHUTTING_DOWN);
                        if (stopBy == 0) {
                            stopBy = System.nanoTime() + STOP_WAIT.toNanos();
                        }
                    }
                }
                if (control.isCancelled() && stopBy == 0) {
                    stopBy = System.nanoTime() + STOP_WAIT.toNanos();
                }
            }
        } finally {
            // Only has an effect when we stop early (gave up waiting, or a task could not be submitted).
            futures.forEach(future -> future.cancel(true));
        }
    }

    private void notifyListeners(Consumer<RunListener> call) {
        for (RunListener listener : deps.listeners()) {
            try {
                call.accept(listener);
            } catch (RuntimeException ex) {
                log.warn("Run listener {} failed", listener.getClass().getName(), ex);
            }
        }
    }
}
