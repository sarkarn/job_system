package com.nns.job.system.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobSystemConfigTest {

    private final CountDownLatch release = new CountDownLatch(1);
    private ThreadPoolTaskExecutor executor;

    @AfterEach
    void tearDown() {
        release.countDown();
        if (executor != null) {
            executor.shutdown();
        }
    }

    @Test
    void fullPool_runsTheTaskInTheSubmittingThread() throws Exception {
        executor = pool(1, 1, 0);
        CountDownLatch started = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            release.await();
            return null;
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        Future<String> overflow = executor.submit(() -> Thread.currentThread().getName());

        assertThat(overflow.get(5, TimeUnit.SECONDS)).isEqualTo(Thread.currentThread().getName());
    }

    @Test
    void shutDownPool_rejectsTasks_insteadOfDroppingThem() {
        executor = pool(1, 1, 0);
        executor.shutdown();

        assertThatThrownBy(() -> executor.submit(() -> "never runs"))
                .isInstanceOf(RejectedExecutionException.class);
    }

    private static ThreadPoolTaskExecutor pool(int core, int max, int queue) {
        JobSystemProperties properties = new JobSystemProperties("test",
                new JobSystemProperties.TaskSettings(1, List.of(Duration.ZERO), 0, Duration.ZERO, true),
                new JobSystemProperties.PoolSettings(core, max, queue),
                new JobSystemProperties.Definitions("classpath:job-definitions/"),
                new JobSystemProperties.RunSettings(4, 100, Duration.ofMinutes(1), Duration.ofHours(6)),
                new JobSystemProperties.Retention(Duration.ofDays(90), "-"),
                new JobSystemProperties.Security(List.of()),
                new JobSystemProperties.Notification("job-system@localhost"),
                new JobSystemProperties.Scheduling(false),
                new JobSystemProperties.CircuitBreakerSettings(true, 50, 10, 20, Duration.ofSeconds(60)));
        ThreadPoolTaskExecutor executor = new JobSystemConfig().jobTaskExecutor(properties);
        executor.initialize();
        return executor;
    }
}
