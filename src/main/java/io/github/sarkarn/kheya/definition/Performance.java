package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.retry.RetryPolicy;

import java.time.Duration;
import java.util.List;

/**
 * Paging, batching, retry and rate-limit settings of a pipeline job. Retries apply to each page
 * read and each batch write on its own, so a failure late in a run doesn't redo the early pages.
 *
 * @param pageSize           records to ask the source for per page
 * @param loadBatchSize      rows per destination write (defaults to pageSize)
 * @param maxPages           a run stops with an error after this many pages, as a safety net
 * @param maxAttempts        attempts per read or write, including the first
 * @param backoffSeconds     wait before each retry; the last entry repeats
 * @param jitter             0..1, random extra fraction added to each wait
 * @param maxDelaySeconds    cap on any single wait, including Retry-After
 * @param rateLimitPerMinute most page reads per minute against the source connection; none if null
 */
public record Performance(Integer pageSize, Integer loadBatchSize, Integer maxPages, Integer maxAttempts,
                          List<Double> backoffSeconds, Double jitter, Double maxDelaySeconds,
                          Integer rateLimitPerMinute) {

    public Performance {
        pageSize = positive("pageSize", pageSize, 500);
        loadBatchSize = positive("loadBatchSize", loadBatchSize, pageSize);
        maxPages = positive("maxPages", maxPages, 1000);
        maxAttempts = positive("maxAttempts", maxAttempts, 4);
        backoffSeconds = backoffSeconds == null ? List.of(1.0, 2.0, 4.0, 8.0, 16.0) : List.copyOf(backoffSeconds);
        if (backoffSeconds.isEmpty() || backoffSeconds.stream().anyMatch(s -> s < 0)) {
            throw new IllegalArgumentException("backoffSeconds must be a non-empty list of non-negative numbers");
        }
        jitter = jitter == null ? 0.25 : jitter;
        if (jitter < 0 || jitter > 1) {
            throw new IllegalArgumentException("jitter must be between 0 and 1");
        }
        maxDelaySeconds = maxDelaySeconds == null ? 300.0 : maxDelaySeconds;
        if (maxDelaySeconds < 0) {
            throw new IllegalArgumentException("maxDelaySeconds must not be negative");
        }
        if (rateLimitPerMinute != null && rateLimitPerMinute < 1) {
            throw new IllegalArgumentException("rateLimitPerMinute must be at least 1");
        }
    }

    public static Performance defaults() {
        return new Performance(null, null, null, null, null, null, null, null);
    }

    /** Retry policy for single reads and writes. Only errors the connector marks retryable are retried. */
    public RetryPolicy retryPolicy() {
        List<Duration> backoff = backoffSeconds.stream().map(Performance::seconds).toList();
        return new RetryPolicy(maxAttempts, backoff, jitter, seconds(maxDelaySeconds), false);
    }

    private static Duration seconds(double seconds) {
        return Duration.ofMillis(Math.round(seconds * 1000));
    }

    private static Integer positive(String name, Integer value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be at least 1, was " + value);
        }
        return value;
    }
}
