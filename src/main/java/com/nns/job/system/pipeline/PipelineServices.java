package com.nns.job.system.pipeline;

import com.nns.job.system.core.ratelimit.RateLimiterRegistry;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.secret.SecretResolver;

/** Shared services every pipeline run uses. */
public record PipelineServices(SecretResolver secrets, RateLimiterRegistry rateLimiters, Sleeper sleeper,
                               PipelineTracker tracker) {
}
