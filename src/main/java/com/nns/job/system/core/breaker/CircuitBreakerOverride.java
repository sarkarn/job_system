package com.nns.job.system.core.breaker;

/**
 * A connection's own circuit breaker settings ({@code "circuitBreaker"} in connections.json); a
 * setting left out takes {@code job-system.circuit-breaker.*}.
 */
public record CircuitBreakerOverride(Boolean enabled, Integer failureRateThreshold, Integer minimumCalls,
                                     Integer slidingWindowSize, Integer waitSeconds) {

    public CircuitBreakerOverride {
        if (failureRateThreshold != null && (failureRateThreshold < 1 || failureRateThreshold > 100)) {
            throw new IllegalArgumentException("circuitBreaker.failureRateThreshold must be a percentage from 1 to 100");
        }
        if (minimumCalls != null && minimumCalls < 1) {
            throw new IllegalArgumentException("circuitBreaker.minimumCalls must be at least 1");
        }
        if (slidingWindowSize != null && slidingWindowSize < 1) {
            throw new IllegalArgumentException("circuitBreaker.slidingWindowSize must be at least 1");
        }
        if (waitSeconds != null && waitSeconds < 1) {
            throw new IllegalArgumentException("circuitBreaker.waitSeconds must be at least 1");
        }
    }
}
