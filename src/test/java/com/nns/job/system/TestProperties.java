package com.nns.job.system;

import com.nns.job.system.config.JobSystemProperties;

import java.time.Duration;
import java.util.List;

/** JobSystemProperties for tests that build components by hand: the defaults, with a few settings changed. */
public final class TestProperties {

    private TestProperties() {
    }

    public static JobSystemProperties with(Duration maxDuration, JobSystemProperties.Notification notification) {
        return new JobSystemProperties("local",
                new JobSystemProperties.TaskSettings(1, List.of(Duration.ZERO), 0, Duration.ZERO, true),
                new JobSystemProperties.PoolSettings(1, 1, 1),
                new JobSystemProperties.Definitions("classpath:job-definitions/"),
                new JobSystemProperties.RunSettings(4, 100, Duration.ofMinutes(1), maxDuration),
                new JobSystemProperties.Retention(Duration.ofDays(90), "-"),
                new JobSystemProperties.Security(List.of()),
                notification,
                new JobSystemProperties.Scheduling(true),
                new JobSystemProperties.CircuitBreakerSettings(true, 50, 10, 20, Duration.ofSeconds(60)));
    }
}
