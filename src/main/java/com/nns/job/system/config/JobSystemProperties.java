package com.nns.job.system.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Settings under the {@code job-system.*} prefix.
 *
 * @param environment name recorded on every run (local, dev, uat, prod, ...)
 */
@ConfigurationProperties("job-system")
public record JobSystemProperties(@DefaultValue("local") String environment,
                                  @DefaultValue TaskSettings task,
                                  @DefaultValue PoolSettings pool) {

    /**
     * Default retry policy for tasks; a job can override it (JobFactory.retryPolicy()).
     * See RetryPolicy for what each setting means.
     */
    public record TaskSettings(@DefaultValue("3") int maxAttempts,
                               @DefaultValue({"10s", "30s", "60s"}) List<Duration> backoff,
                               @DefaultValue("0.25") double jitter,
                               @DefaultValue("5m") Duration maxDelay,
                               @DefaultValue("true") boolean retryUnclassified) {
    }

    /** The one thread pool shared by the tasks of all jobs. */
    public record PoolSettings(@DefaultValue("10") int coreSize,
                               @DefaultValue("10") int maxSize,
                               @DefaultValue("500") int queueCapacity) {
    }
}
