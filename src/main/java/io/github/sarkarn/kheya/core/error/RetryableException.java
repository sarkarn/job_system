package io.github.sarkarn.kheya.core.error;

import java.time.Duration;

/**
 * A failure that may go away if the work is tried again: a timeout, a dropped connection,
 * HTTP 429 or 5xx. The task is retried with backoff. If the remote side said how long to wait
 * (an HTTP Retry-After header, for example), pass it as {@code retryAfter}; the retry waits at
 * least that long.
 */
public class RetryableException extends RuntimeException {

    private final Duration retryAfter;

    public RetryableException(String message) {
        this(message, null, null);
    }

    public RetryableException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public RetryableException(String message, Throwable cause, Duration retryAfter) {
        super(message, cause);
        this.retryAfter = retryAfter;
    }

    /** How long the remote side asked us to wait, or {@code null} if it didn't say. */
    public Duration getRetryAfter() {
        return retryAfter;
    }
}
