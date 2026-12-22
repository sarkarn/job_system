package com.nns.job.system.core;

import java.time.Duration;
import java.util.Objects;

/**
 * How often a failing task is retried. Phase 1 replaces this with per-job policies that
 * only retry retryable errors and back off exponentially.
 */
public record RetrySettings(int maxAttempts, Duration delay) {

    public RetrySettings {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1, was " + maxAttempts);
        }
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative, was " + delay);
        }
    }
}
