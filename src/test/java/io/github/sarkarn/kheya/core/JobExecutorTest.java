package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.core.retry.Sleeper;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import io.github.sarkarn.kheya.util.ErrorMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobExecutorTest {

    /** Retries everything, three attempts, no waiting: the old behaviour with a zero delay. */
    private static final RetryPolicy THREE_ATTEMPTS_NO_DELAY =
            new RetryPolicy(3, List.of(Duration.ZERO), 0, Duration.ZERO, true);

    private final List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());
    private final Sleeper recordingSleeper = sleeps::add;
    private final FakeJobInstanceService jobInstances = new FakeJobInstanceService();
    private final FakeJobTaskInstanceService taskInstances = new FakeJobTaskInstanceService();
    private final ActiveRuns activeRuns = new ActiveRuns();
    private final RecordingListener listener = new RecordingListener();
    private ExecutorService pool;
    private AsyncTaskExecutor taskExecutor;
    private final String job = "UnitJob";

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
        taskExecutor = new TaskExecutorAdapter(pool);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void allTasksSucceed_jobSucceeds() {
        AtomicInteger postCallbacks = new AtomicInteger();
        JobInstance result = run(factory(null, () -> List.of(
                new ScriptedTask(postCallbacks), new ScriptedTask(postCallbacks), new ScriptedTask(postCallbacks))));

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(result.getJobName()).isEqualTo("UnitJob");
        assertThat(result.getStartTime()).isNotNull();
        assertThat(result.getEndTime()).isNotNull();
        assertThat(result.getFailureReason()).isNull();
        assertThat(taskInstances.all()).hasSize(3).allSatisfy(task -> {
            assertThat(task.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(task.getJobInstanceId()).isEqualTo(result.getId());
            assertThat(task.getEndTime()).isNotNull();
        });
        assertThat(postCallbacks).hasValue(3);
    }

    @Test
    void oneTaskAlwaysFails_jobFailsAfterAllTasksFinish_andReasonIsStored() {
        ScriptedTask failing = new ScriptedTask(null, Integer.MAX_VALUE);
        JobInstance result = run(factory(null, () -> List.of(new ScriptedTask(null), failing, new ScriptedTask(null))));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getFailureReason())
                .startsWith("1 of 3 tasks failed")
                .contains("boom on attempt 3");
        assertThat(failing.attempts).hasValue(3);
        assertThat(taskInstances.all()).extracting(JobTaskInstance::getStatus)
                .containsExactlyInAnyOrder(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.SUCCEEDED);
        JobTaskInstance failedTask = taskInstances.all().stream()
                .filter(t -> t.getStatus() == RunStatus.FAILED).findFirst().orElseThrow();
        assertThat(failedTask.getFailureReason()).contains("boom on attempt 3");
        // The job is recorded once at start and once at the end: no later update flips it back.
        assertThat(jobInstances.updates).hasValue(1);
    }

    @Test
    void taskThatFailsOnce_isRetried_andSucceeds() {
        ScriptedTask flaky = new ScriptedTask(null, 1);
        JobInstance result = run(factory(null, () -> List.of(flaky)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(flaky.attempts).hasValue(2);
        assertThat(taskInstances.all()).singleElement()
                .extracting(JobTaskInstance::getStatus).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void taskReturningNull_fails() {
        Task nullTask = new Task(null) {
            @Override
            public JobTaskResult execute() {
                return null;
            }
        };
        JobInstance result = run(factory(null, () -> List.of(nullTask)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getFailureReason()).contains("returned no result");
    }

    @Test
    void failingPostExecuteCallback_failsTheTask_withoutRerunningIt() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = new Task(instance -> {
            throw new IllegalStateException("post callback broke");
        }) {
            @Override
            public JobTaskResult execute() {
                attempts.incrementAndGet();
                return new JobTaskResult();
            }
        };
        JobInstance result = run(factory(null, () -> List.of(task)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getFailureReason()).contains("post callback broke");
        assertThat(attempts).hasValue(1);
    }

    @Test
    void failingPreExecuteCallback_failsTheJob_andRunsNoTasks() {
        AtomicInteger created = new AtomicInteger();
        JobInstance result = run(factory(
                () -> {
                    throw new IllegalStateException("not ready");
                },
                () -> {
                    created.incrementAndGet();
                    return List.of(new ScriptedTask(null));
                }));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getFailureReason()).contains("not ready");
        assertThat(result.getId()).isNotNull();
        assertThat(created).hasValue(0);
        assertThat(taskInstances.all()).isEmpty();
    }

    @Test
    void taskThrowingAnError_isRecordedAsFailed_notLeftRunning() {
        Task task = new Task(null) {
            @Override
            public JobTaskResult execute() {
                throw new AssertionError("invariant broken");
            }
        };
        JobInstance result = run(factory(null, () -> List.of(task)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getFailureReason()).contains("invariant broken");
        assertThat(taskInstances.all()).singleElement().satisfies(instance -> {
            assertThat(instance.getStatus()).isEqualTo(RunStatus.FAILED);
            assertThat(instance.getFailureReason()).contains("invariant broken");
        });
    }

    @Test
    void preExecuteCallbackThrowingAnError_recordsTheJobAsFailed_andRethrows() {
        JobExecutor executor = new JobExecutor(job, factory(
                () -> {
                    throw new AssertionError("fatal");
                },
                List::of), RunTrigger.MANUAL, RunOptions.NONE, dependencies(THREE_ATTEMPTS_NO_DELAY));

        assertThatThrownBy(executor::execute).isInstanceOf(AssertionError.class);
        assertThat(jobInstances.last.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(jobInstances.last.getFailureReason()).contains("fatal");
    }

    @Test
    void taskPoolThatRejectsTasks_failsTheJob_insteadOfHanging() {
        pool.shutdown();
        JobInstance result = run(factory(null, () -> List.of(new ScriptedTask(null))));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getFailureReason()).contains("Rejected");
    }

    @Test
    void jobWithoutTasks_succeeds() {
        JobInstance result = run(factory(null, List::of));

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void longFailureReason_isTruncated() {
        String huge = "x".repeat(10_000);
        Task task = new Task(null) {
            @Override
            public JobTaskResult execute() {
                throw new IllegalStateException(huge);
            }
        };
        JobInstance result = run(factory(null, () -> List.of(task)));

        assertThat(result.getFailureReason()).hasSizeLessThanOrEqualTo(ErrorMessages.MAX_LENGTH);
        assertThat(taskInstances.all().get(0).getFailureReason()).hasSize(ErrorMessages.MAX_LENGTH);
    }

    // ------------------------------------------------------------------ Phase 1: retry by error class

    @Test
    void retryableError_isRetriedWithTheBackoffSchedule() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = throwing(attempts, () -> new RetryableException("HTTP 503"));
        RetryPolicy policy = policy(4, false, Duration.ofSeconds(1), Duration.ofSeconds(2));

        JobInstance result = runWithDefaultPolicy(factory(null, () -> List.of(task)), policy);

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(attempts).hasValue(4);
        // The last backoff entry repeats; no wait after the final attempt.
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(2));
        assertThat(taskInstances.all()).singleElement().satisfies(instance -> {
            assertThat(instance.getAttempts()).isEqualTo(4);
            assertThat(instance.getErrorClass()).isEqualTo(RetryableException.class.getName());
        });
        assertThat(result.getErrorClass()).isEqualTo(RetryableException.class.getName());
    }

    @Test
    void retryAfter_longerThanTheBackoff_isHonoured() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = throwing(attempts,
                () -> new RetryableException("HTTP 429", null, Duration.ofSeconds(45)));

        runWithDefaultPolicy(factory(null, () -> List.of(task)), policy(2, false, Duration.ofSeconds(1)));

        assertThat(sleeps).containsExactly(Duration.ofSeconds(45));
    }

    @Test
    void nonRetryableError_failsOnTheFirstAttempt() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = throwing(attempts, () -> new NonRetryableException("HTTP 401: bad credentials"));

        JobInstance result = run(factory(null, () -> List.of(task)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(attempts).hasValue(1);
        assertThat(sleeps).isEmpty();
        assertThat(taskInstances.all().get(0).getAttempts()).isEqualTo(1);
        assertThat(result.getErrorClass()).isEqualTo(NonRetryableException.class.getName());
    }

    @Test
    void unclassifiedError_isNotRetried_whenThePolicySaysSo() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = throwing(attempts, () -> new IllegalStateException("bug"));

        runWithDefaultPolicy(factory(null, () -> List.of(task)), policy(3, false, Duration.ofSeconds(1)));

        assertThat(attempts).hasValue(1);
    }

    @Test
    void interruptedTask_isNotRetried_evenIfItWrapsTheInterrupt() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = new Task(null) {
            @Override
            public JobTaskResult execute() {
                attempts.incrementAndGet();
                Thread.currentThread().interrupt(); // as if the run had been cancelled mid-call
                throw new IllegalStateException("wrapped: java.lang.InterruptedException");
            }
        };

        JobInstance result = run(factory(null, () -> List.of(task)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(attempts).hasValue(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void jobsOwnRetryPolicy_overridesTheDefault() {
        AtomicInteger attempts = new AtomicInteger();
        Task task = throwing(attempts, () -> new RetryableException("timeout"));

        run(factory(null, RetryPolicy.noRetry(), () -> List.of(task)));

        assertThat(attempts).hasValue(1);
    }

    // ------------------------------------------------------------------ Phase 1: PARTIAL and counters

    @Test
    void failedRecords_makeTheTaskAndTheJobPartial_andCountersAreSummed() {
        JobInstance result = run(factory(null, () -> List.of(
                returning(new JobTaskResult(100, 98, 2, 1)),
                returning(new JobTaskResult(50, 50, 0, 2)))));

        assertThat(result.getStatus()).isEqualTo(RunStatus.PARTIAL);
        assertThat(result.getRecordsRead()).isEqualTo(150);
        assertThat(result.getRecordsLoaded()).isEqualTo(148);
        assertThat(result.getRecordsFailed()).isEqualTo(2);
        assertThat(result.getPages()).isEqualTo(3);
        assertThat(result.getFailureReason()).isEqualTo("2 records failed");
        assertThat(result.getErrorClass()).isNull();
        assertThat(taskInstances.all()).extracting(JobTaskInstance::getStatus)
                .containsExactlyInAnyOrder(RunStatus.PARTIAL, RunStatus.SUCCEEDED);
        JobTaskInstance partial = taskInstances.all().stream()
                .filter(t -> t.getStatus() == RunStatus.PARTIAL).findFirst().orElseThrow();
        assertThat(partial.getRecordsFailed()).isEqualTo(2);
        assertThat(partial.getFailureReason()).isEqualTo("2 records failed");
    }

    @Test
    void aFailedTask_outranksPartialTasks() {
        JobInstance result = run(factory(null, () -> List.of(
                returning(JobTaskResult.records(10, 9, 1)),
                throwing(new AtomicInteger(), () -> new NonRetryableException("down")))));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getRecordsFailed()).isEqualTo(1);
        assertThat(result.getFailureReason()).startsWith("1 of 2 tasks failed");
    }

    @Test
    void aTasksWatermark_isStoredOnTheRun_unlessTheRunFails() {
        JobInstance succeeded = run(factory(null, () -> List.of(returning(new JobTaskResult(5, 5, 0, 1, "2026-01-02T00:00:00Z")))));
        assertThat(succeeded.getNewWatermark()).isEqualTo("2026-01-02T00:00:00Z");

        JobInstance failed = run(factory(null, () -> List.of(
                returning(new JobTaskResult(5, 5, 0, 1, "2026-01-02T00:00:00Z")),
                throwing(new AtomicInteger(), () -> new NonRetryableException("down")))));
        assertThat(failed.getNewWatermark()).isNull();
    }

    @Test
    void aFailedTask_contributesTheCountsItRecordedBeforeFailing() {
        Task halfDone = new Task(null) {
            @Override
            public JobTaskResult execute() {
                getJobTaskInstance().setRecordsRead(300);
                getJobTaskInstance().setRecordsLoaded(290);
                getJobTaskInstance().setRecordsFailed(10);
                getJobTaskInstance().setPages(3);
                throw new NonRetryableException("source went away");
            }
        };

        JobInstance result = run(factory(null, () -> List.of(halfDone)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(result.getRecordsRead()).isEqualTo(300);
        assertThat(result.getRecordsLoaded()).isEqualTo(290);
        assertThat(result.getRecordsFailed()).isEqualTo(10);
        assertThat(result.getPages()).isEqualTo(3);
        assertThat(taskInstances.all()).singleElement().satisfies(task -> assertThat(task.getRecordsLoaded()).isEqualTo(290));
    }

    @Test
    void aJobWithoutRunOptions_refusesThem() {
        JobFactory plain = factory(null, List::of);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> plain.checkOptions(new RunOptions(true, null, null)))
                .isInstanceOf(io.github.sarkarn.kheya.core.error.InvalidRunRequestException.class)
                .hasMessage("Job 'UnitJob' does not support dry runs");
        plain.checkOptions(RunOptions.NONE);
    }

    @Test
    void triggerAndEnvironment_areRecorded() {
        JobInstance result = run(factory(null, List::of));

        assertThat(result.getTriggerSource()).isEqualTo(RunTrigger.MANUAL);
        assertThat(result.getEnvironment()).isEqualTo("unit-test");
    }

    // ------------------------------------------------------------------ claims, cancellation, listeners

    @Test
    void aSecondRun_whileTheJobIsRunning_isRefused_andTheJobIsReleasedAfterwards() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        JobFactory blocking = factory(null, () -> List.of(blockingTask(started, release)));
        JobExecutor first = new JobExecutor(job, blocking, RunTrigger.MANUAL, RunOptions.NONE,
                dependencies(THREE_ATTEMPTS_NO_DELAY));
        RunControl control = first.begin();
        java.util.concurrent.Future<JobInstance> firstResult = pool.submit(first::proceed);
        assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> run(factory(null, List::of)))
                .isInstanceOf(io.github.sarkarn.kheya.core.error.JobAlreadyRunningException.class)
                .hasMessageContaining("run " + control.runId());
        assertThat(activeRuns.contains(control.runId())).isTrue();

        release.countDown();
        assertThat(firstResult.get(5, java.util.concurrent.TimeUnit.SECONDS).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(activeRuns.size()).isZero();
        assertThat(jobInstances.claims).isEmpty();
        assertThat(run(factory(null, List::of)).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void cancel_interruptsTheTasks_andTheRunEndsCancelled_withoutAWatermark() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        Task blocking = new Task(null) {
            @Override
            public JobTaskResult execute() throws Exception {
                attempts.incrementAndGet();
                started.countDown();
                never.await();
                return new JobTaskResult();
            }
        };
        JobFactory factory = factory(null, () -> List.of(blocking, returning(new JobTaskResult(1, 1, 0, 1, "w1"))));
        JobExecutor executor = new JobExecutor(job, factory, RunTrigger.MANUAL, RunOptions.NONE,
                dependencies(THREE_ATTEMPTS_NO_DELAY));
        RunControl control = executor.begin();
        java.util.concurrent.Future<JobInstance> result = pool.submit(executor::proceed);
        assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (taskInstances.all().stream().noneMatch(t -> t.getStatus() == RunStatus.SUCCEEDED)) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(5);
        }

        assertThat(control.cancel("stop please")).isTrue();
        assertThat(control.cancel("again")).isFalse();
        JobInstance run = result.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(run.getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run.getFailureReason()).isEqualTo("Cancelled: stop please");
        assertThat(run.getNewWatermark()).isNull();
        assertThat(attempts).hasValue(1); // an interrupted task is not retried
        assertThat(taskInstances.all()).extracting(JobTaskInstance::getStatus)
                .containsExactlyInAnyOrder(RunStatus.CANCELLED, RunStatus.SUCCEEDED);
        assertThat(activeRuns.size()).isZero();
        assertThat(jobInstances.claims).isEmpty();
    }

    @Test
    void cancelBeforeTheTasksStart_runsNoTask() {
        AtomicInteger attempts = new AtomicInteger();
        JobInstancePreExecuteCallback cancelItself = () -> activeRuns.all().forEach(run -> run.cancel("not today"));
        JobInstance result = run(factory(cancelItself, () -> List.of(throwing(attempts, IllegalStateException::new))));

        assertThat(result.getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(result.getFailureReason()).isEqualTo("Cancelled: not today");
        assertThat(attempts).hasValue(0);
    }

    @Test
    void listeners_hearTheStart_theEnd_andEachRetry_andCannotBreakTheRun() {
        listener.failOnFinish = true;
        ScriptedTask flaky = new ScriptedTask(null, 2);
        JobInstance result = run(factory(null, () -> List.of(flaky)));

        assertThat(result.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(listener.events).containsExactly("started RUNNING", "retry UnitJob", "retry UnitJob",
                "finished SUCCEEDED");
    }

    private static Task blockingTask(java.util.concurrent.CountDownLatch started,
                                     java.util.concurrent.CountDownLatch release) {
        return new Task(null) {
            @Override
            public JobTaskResult execute() throws Exception {
                started.countDown();
                release.await();
                return new JobTaskResult();
            }
        };
    }

    private static final class RecordingListener implements RunListener {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        volatile boolean failOnFinish;

        @Override
        public void runStarted(JobFactory job, JobInstance run) {
            events.add("started " + run.getStatus());
        }

        @Override
        public void runFinished(JobFactory job, JobInstance run) {
            events.add("finished " + run.getStatus());
            if (failOnFinish) {
                throw new IllegalStateException("listener bug");
            }
        }

        @Override
        public void retrying(String jobName, Throwable error) {
            events.add("retry " + jobName);
        }
    }

    // ------------------------------------------------------------------ helpers

    private JobInstance run(JobFactory factory) {
        return runWithDefaultPolicy(factory, THREE_ATTEMPTS_NO_DELAY);
    }

    private JobInstance runWithDefaultPolicy(JobFactory factory, RetryPolicy defaultPolicy) {
        return new JobExecutor(job, factory, RunTrigger.MANUAL, RunOptions.NONE, dependencies(defaultPolicy)).execute();
    }

    private JobExecutor.Dependencies dependencies(RetryPolicy defaultPolicy) {
        return new JobExecutor.Dependencies(taskExecutor, defaultPolicy, recordingSleeper, "unit-test",
                jobInstances, taskInstances, activeRuns, List.of(listener));
    }

    private static RetryPolicy policy(int maxAttempts, boolean retryUnclassified, Duration... backoff) {
        return new RetryPolicy(maxAttempts, List.of(backoff), 0, Duration.ofMinutes(5), retryUnclassified);
    }

    private static Task throwing(AtomicInteger attempts, Supplier<RuntimeException> error) {
        return new Task(null) {
            @Override
            public JobTaskResult execute() {
                attempts.incrementAndGet();
                throw error.get();
            }
        };
    }

    private static Task returning(JobTaskResult result) {
        return new Task(null) {
            @Override
            public JobTaskResult execute() {
                return result;
            }
        };
    }

    private static JobFactory factory(JobInstancePreExecuteCallback pre, Supplier<List<Task>> tasks) {
        return factory(pre, null, tasks);
    }

    private static JobFactory factory(JobInstancePreExecuteCallback pre, RetryPolicy retryPolicy,
                                      Supplier<List<Task>> tasks) {
        return new JobFactory() {
            @Override
            public String jobName() {
                return "UnitJob";
            }

            @Override
            public JobInstancePreExecuteCallback preExecuteCallback() {
                return pre;
            }

            @Override
            public RetryPolicy retryPolicy() {
                return retryPolicy;
            }

            @Override
            public List<Task> createTasks() {
                return tasks.get();
            }
        };
    }

    /** Fails on its first {@code failures} attempts, then succeeds. */
    private static final class ScriptedTask extends Task {
        final AtomicInteger attempts = new AtomicInteger();
        private final int failures;

        ScriptedTask(AtomicInteger postCallbackCounter) {
            this(postCallbackCounter, 0);
        }

        ScriptedTask(AtomicInteger postCallbackCounter, int failures) {
            super(postCallbackCounter == null ? null : instance -> postCallbackCounter.incrementAndGet());
            this.failures = failures;
        }

        @Override
        public JobTaskResult execute() {
            int attempt = attempts.incrementAndGet();
            if (attempt <= failures) {
                throw new IllegalStateException("boom on attempt " + attempt);
            }
            return new JobTaskResult();
        }
    }

    private static final class FakeJobInstanceService implements JobInstanceService {
        private final AtomicLong ids = new AtomicLong();
        final AtomicInteger updates = new AtomicInteger();
        volatile JobInstance last;

        /** Job name -> the run holding it, like JOB_LOCK. */
        final java.util.Map<String, Long> claims = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public synchronized boolean startRun(JobInstance run, int queueCapacity, int groupCap,
                                             java.util.function.LongConsumer onCreated) {
            Long holder = claims.get(run.getJobName());
            if (holder != null) {
                throw new io.github.sarkarn.kheya.core.error.JobAlreadyRunningException(run.getJobName(), holder);
            }
            run.setId(ids.incrementAndGet());
            claims.put(run.getJobName(), run.getId());
            last = run;
            onCreated.accept(run.getId());
            return true;
        }

        @Override
        public java.util.Optional<Long> finishRun(JobInstance run) {
            updates.incrementAndGet();
            last = run;
            claims.remove(run.getJobName(), run.getId());
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<JobInstance> claimQueued(Long runId, String nodeId, String definitionHash,
                                                          java.util.function.LongConsumer onClaimed) {
            return java.util.Optional.empty();
        }

        @Override
        public QueuedEnd endQueued(Long runId, RunStatus status, String reason) {
            return new QueuedEnd(false, null);
        }

        @Override
        public List<Long> queuedClaimHolders() {
            return List.of();
        }

        @Override
        public int queuedCount(String jobName) {
            return 0;
        }

        @Override
        public List<Long> triggeredRuns(Long runId) {
            return List.of();
        }

        @Override
        public boolean ranSince(String jobName, java.time.Instant time) {
            return false;
        }

        @Override
        public List<JobInstance> finishedRuns(String jobName, int limit, boolean includeDryRuns) {
            return List.of();
        }

        @Override
        public java.util.Optional<JobInstance> lastRunWithStatus(String jobName, RunStatus status) {
            return java.util.Optional.empty();
        }

        @Override
        public JobInstance updateJobInstance(JobInstance jobInstance) {
            updates.incrementAndGet();
            last = jobInstance;
            return jobInstance;
        }

        @Override
        public List<JobInstance> recentRuns(String jobName, int limit) {
            return List.of();
        }

        @Override
        public List<JobInstance> findByStatus(RunStatus status) {
            return List.of();
        }

        @Override
        public java.util.Optional<Long> runningRunId(String jobName) {
            return java.util.Optional.ofNullable(claims.get(jobName));
        }

        @Override
        public boolean failIfAbandoned(Long runId, String reason, String thisNode, java.time.Duration heartbeatTimeout) {
            return false;
        }

        @Override
        public void heartbeat(java.util.Collection<Long> runIds) {
        }

        @Override
        public java.util.Map<Long, String> cancelRequests(java.util.Collection<Long> runIds) {
            return java.util.Map.of();
        }

        @Override
        public boolean requestCancel(Long runId, String reason) {
            return false;
        }

        @Override
        public int releaseOrphanClaims() {
            return 0;
        }

        @Override
        public List<Long> fillGroupPlaces(Map<String, Integer> caps) {
            return List.of();
        }

        @Override
        public int runningInGroup(String group) {
            return 0;
        }

        @Override
        public java.util.Optional<Long> releaseJob(String jobName, Long runId) {
            claims.remove(jobName, runId);
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<JobInstance> findById(Long id) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<JobInstance> findByRequestKey(String jobName, String requestKey) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<java.time.Instant> lastEndTime(String jobName) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<JobInstance> findLatestRun(String jobName) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<String> lastWatermark(String jobName) {
            return java.util.Optional.empty();
        }
    }

    private static final class FakeJobTaskInstanceService implements JobTaskInstanceService {
        private final AtomicLong ids = new AtomicLong();
        private final List<JobTaskInstance> saved = Collections.synchronizedList(new ArrayList<>());

        @Override
        public JobTaskInstance createJobTaskInstance(JobTaskInstance instance) {
            instance.setId(ids.incrementAndGet());
            saved.add(instance);
            return instance;
        }

        @Override
        public JobTaskInstance updateJobTaskInstance(JobTaskInstance instance) {
            return instance;
        }

        @Override
        public List<JobTaskInstance> findByJobInstanceId(Long jobInstanceId) {
            return all().stream().filter(t -> jobInstanceId.equals(t.getJobInstanceId())).toList();
        }

        List<JobTaskInstance> all() {
            synchronized (saved) {
                return List.copyOf(saved);
            }
        }
    }
}
