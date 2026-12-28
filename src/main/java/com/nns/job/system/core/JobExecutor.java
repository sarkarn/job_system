package com.nns.job.system.core;

import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobTaskInstanceService;
import com.nns.job.system.util.ErrorMessages;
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

/**
 * Runs one instance of a job. {@link #begin()} records the run and claims the job (at most one
 * run per job); {@link #proceed()} then runs the pre-execute callback and all tasks in parallel on
 * the task pool, waits for every one of them, and records the outcome (see {@link JobOutcome}).
 * The two halves usually run on different threads: the caller's, then a run pool thread.
 */
@Slf4j
public class JobExecutor {

    /** MDC keys set while a run's threads work for it; the log pattern prints them. */
    public static final String MDC_JOB = "jobCode";
    public static final String MDC_RUN = "runId";

    static final String SHUTTING_DOWN = "The application is shutting down";

    /** How long a cancelled run waits for its tasks to stop before it gives up on them. */
    private static final Duration STOP_WAIT = Duration.ofSeconds(30);

    /** What every job execution needs, shared across runs. */
    record Dependencies(AsyncTaskExecutor taskExecutor,
                        RetryPolicy defaultRetryPolicy,
                        Sleeper sleeper,
                        String environment,
                        JobInstanceService jobInstanceService,
                        JobTaskInstanceService jobTaskInstanceService,
                        ActiveRuns activeRuns,
                        List<RunListener> listeners) {
    }

    private final JobEntity job;
    private final JobFactory jobFactory;
    private final RunTrigger trigger;
    private final RunOptions options;
    private final Dependencies deps;
    private final JobInstance jobInstance = new JobInstance();
    private final JobInstanceLifeCycleCallback lifeCycle;
    private RunControl control;
    private String definitionHash;

    JobExecutor(JobEntity job, JobFactory jobFactory, RunTrigger trigger, RunOptions options, Dependencies deps) {
        this.job = job;
        this.jobFactory = jobFactory;
        this.trigger = trigger;
        this.options = options;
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
     * @throws com.nns.job.system.core.error.JobAlreadyRunningException if the job has a run in progress
     */
    RunControl begin() {
        jobInstance.setJobId(job.getId());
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
            lifeCycle.onStart(job.getCode(), id -> {
                control = new RunControl(id, job.getCode());
                deps.activeRuns().add(control);
            });
        } catch (RuntimeException ex) {
            if (control != null) {
                deps.activeRuns().remove(control.runId());
            }
            throw ex;
        }
        return control;
    }

    /** The run could not be started after {@link #begin()}: records it FAILED and releases the job. */
    void abandon(String reason) {
        JobOutcome outcome = new JobOutcome();
        outcome.jobFailed(reason, null);
        try {
            lifeCycle.onFinish(outcome);
        } finally {
            deps.activeRuns().remove(control.runId());
        }
    }

    /** Runs the job begun by {@link #begin()} and returns the finished job instance. */
    JobInstance proceed() {
        boolean entered = control.enter();
        MDC.put(MDC_JOB, job.getCode());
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
            lifeCycle.onFinish(outcome);
            throw err;
        }
        if (control.isCancelled()) {
            outcome.cancelled(control.cancelReason());
        }
        Thread.interrupted(); // a late cancel must not break saving the run's end
        lifeCycle.onFinish(outcome);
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
        Consumer<Exception> onRetry = error -> notifyListeners(listener -> listener.retrying(job.getCode(), error));
        List<Task> tasks = jobFactory.createTasks(new RunContext(control.runId(), job.getCode(), options));
        List<JobTaskExecutor> runners = new ArrayList<>(tasks.size());
        List<Future<JobTaskResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (Task task : tasks) {
                JobTaskExecutor taskRunner = new JobTaskExecutor(task, job.getId(), control, retryPolicy,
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
