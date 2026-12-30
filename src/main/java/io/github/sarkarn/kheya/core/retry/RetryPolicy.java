package io.github.sarkarn.kheya.core.retry;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RecordRejectedException;
import io.github.sarkarn.kheya.core.error.RetryableException;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * When and how long to wait before a failed task is tried again.
 *
 * <p>What is retried depends on the class of the error:
 * <ul>
 *   <li>{@link RetryableException}: always retried (while attempts remain).</li>
 *   <li>{@link NonRetryableException}, {@link RecordRejectedException}, {@link InterruptedException}:
 *       never retried.</li>
 *   <li>Any other exception: retried only if {@code retryUnclassified} is true. This keeps tasks
 *       that throw plain exceptions working as before; new code should throw the classes above.</li>
 * </ul>
 *
 * <p>Delay before retry n (1-based) is {@code backoff[n-1]} (the last entry repeats), plus a random
 * 0..{@code jitter} fraction of it, raised to the error's Retry-After if that is longer, and capped
 * at {@code maxDelay}.
 *
 * @param maxAttempts       total attempts, including the first; 1 means no retries
 * @param backoff           base delay before each retry
 * @param jitter            0..1, the largest random fraction added to a delay
 * @param maxDelay          upper limit for any single delay, Retry-After included
 * @param retryUnclassified whether exceptions of other classes are retried
 */
public record RetryPolicy(int maxAttempts, List<Duration> backoff, double jitter, Duration maxDelay,
                          boolean retryUnclassified) {

    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1, was " + maxAttempts);
        }
        Objects.requireNonNull(backoff, "backoff");
        if (backoff.isEmpty()) {
            throw new IllegalArgumentException("backoff must have at least one entry");
        }
        backoff = List.copyOf(backoff);
        for (Duration delay : backoff) {
            if (delay.isNegative()) {
                throw new IllegalArgumentException("backoff entries must not be negative, was " + delay);
            }
        }
        if (jitter < 0 || jitter > 1) {
            throw new IllegalArgumentException("jitter must be between 0 and 1, was " + jitter);
        }
        Objects.requireNonNull(maxDelay, "maxDelay");
        if (maxDelay.isNegative()) {
            throw new IllegalArgumentException("maxDelay must not be negative, was " + maxDelay);
        }
    }

    /** A policy that never retries. */
    public static RetryPolicy noRetry() {
        return new RetryPolicy(1, List.of(Duration.ZERO), 0, Duration.ZERO, false);
    }

    /** Whether a failure with this error may be retried (attempts permitting). */
    public boolean shouldRetry(Throwable error) {
        if (error instanceof RetryableException) {
            return true;
        }
        if (error instanceof NonRetryableException
                || error instanceof RecordRejectedException
                || error instanceof InterruptedException
                || error instanceof Error) {
            return false;
        }
        return retryUnclassified;
    }

    /**
     * Delay before the next attempt.
     *
     * @param failedAttempt  the attempt that just failed, starting at 1
     * @param error          what it failed with
     * @param randomFraction a random number in [0, 1) that scales the jitter
     */
    public Duration delayBeforeRetry(int failedAttempt, Throwable error, double randomFraction) {
        Duration base = backoff.get(Math.min(Math.max(failedAttempt, 1), backoff.size()) - 1);
        Duration delay = base.plusMillis(Math.round(base.toMillis() * jitter * randomFraction));
        if (error instanceof RetryableException retryable && retryable.getRetryAfter() != null
                && retryable.getRetryAfter().compareTo(delay) > 0) {
            delay = retryable.getRetryAfter();
        }
        return delay.compareTo(maxDelay) > 0 ? maxDelay : delay;
    }
}
