package com.nns.job.system.pipeline;

import com.nns.job.system.core.breaker.CircuitBreakers;
import com.nns.job.system.core.ratelimit.RateLimiterRegistry;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.secret.SecretResolver;

import java.util.function.BiConsumer;

/**
 * Shared services every pipeline run uses.
 *
 * @param retrying told (job name, error) about each page read or batch write about to be retried
 */
public record PipelineServices(SecretResolver secrets, RateLimiterRegistry rateLimiters, Sleeper sleeper,
                               PipelineTracker tracker, BiConsumer<String, Exception> retrying,
                               CircuitBreakers breakers) {

    public PipelineServices(SecretResolver secrets, RateLimiterRegistry rateLimiters, Sleeper sleeper,
                            PipelineTracker tracker, BiConsumer<String, Exception> retrying) {
        this(secrets, rateLimiters, sleeper, tracker, retrying, CircuitBreakers.disabled());
    }

    public PipelineServices(SecretResolver secrets, RateLimiterRegistry rateLimiters, Sleeper sleeper,
                            PipelineTracker tracker) {
        this(secrets, rateLimiters, sleeper, tracker, (jobName, error) -> {
        });
    }
}
