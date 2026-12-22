package com.nns.job.system.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Settings under the {@code job-system.*} prefix. */
@ConfigurationProperties("job-system")
public record JobSystemProperties(@DefaultValue TaskSettings task, @DefaultValue PoolSettings pool) {

    /** Retry behaviour for every task. */
    public record TaskSettings(@DefaultValue("3") int maxAttempts, @DefaultValue("30s") Duration retryDelay) {
    }

    /** The one thread pool shared by the tasks of all jobs. */
    public record PoolSettings(@DefaultValue("10") int coreSize,
                               @DefaultValue("10") int maxSize,
                               @DefaultValue("500") int queueCapacity) {
    }
}
