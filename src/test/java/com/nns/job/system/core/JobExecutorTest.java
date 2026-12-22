package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobTaskInstanceService;
import com.nns.job.system.util.ErrorMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobExecutorTest {

    private static final RetrySettings THREE_ATTEMPTS_NO_DELAY = new RetrySettings(3, Duration.ZERO);

    private final FakeJobInstanceService jobInstances = new FakeJobInstanceService();
    private final FakeJobTaskInstanceService taskInstances = new FakeJobTaskInstanceService();
    private ExecutorService pool;
    private AsyncTaskExecutor taskExecutor;
    private JobEntity job;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
        taskExecutor = new TaskExecutorAdapter(pool);
        job = new JobEntity();
        job.setId(7L);
        job.setCode("UnitJob");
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
        assertThat(result.getJobId()).isEqualTo(7L);
        assertThat(result.getStartTime()).isNotNull();
        assertThat(result.getEndTime()).isNotNull();
        assertThat(result.getFailureReason()).isNull();
        assertThat(taskInstances.all()).hasSize(3).allSatisfy(task -> {
            assertThat(task.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(task.getJobInstanceId()).isEqualTo(result.getId());
            assertThat(task.getJobId()).isEqualTo(7L);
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
                List::of), taskExecutor, THREE_ATTEMPTS_NO_DELAY, jobInstances, taskInstances);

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

    // ------------------------------------------------------------------ helpers

    private JobInstance run(JobFactory factory) {
        return new JobExecutor(job, factory, taskExecutor, THREE_ATTEMPTS_NO_DELAY, jobInstances, taskInstances)
                .execute();
    }

    private static JobFactory factory(JobInstancePreExecuteCallback pre, Supplier<List<Task>> tasks) {
        return new JobFactory() {
            @Override
            public String jobCode() {
                return "UnitJob";
            }

            @Override
            public JobInstancePreExecuteCallback preExecuteCallback() {
                return pre;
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

        @Override
        public JobInstance createJobInstance(JobInstance jobInstance) {
            jobInstance.setId(ids.incrementAndGet());
            last = jobInstance;
            return jobInstance;
        }

        @Override
        public JobInstance updateJobInstance(JobInstance jobInstance) {
            updates.incrementAndGet();
            last = jobInstance;
            return jobInstance;
        }

        @Override
        public void deleteJobInstanceOlderThanNinetyDays() {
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
        public void deleteTaskInstanceOlderThanNinetyDays() {
        }

        List<JobTaskInstance> all() {
            synchronized (saved) {
                return List.copyOf(saved);
            }
        }
    }
}
