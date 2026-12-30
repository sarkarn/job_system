package io.github.sarkarn.kheya.core.error;

/**
 * A failure that trying again cannot fix: bad configuration, HTTP 4xx (other than 429),
 * invalid credentials, a programming error. The task fails at once, without retries.
 */
public class NonRetryableException extends RuntimeException {

    public NonRetryableException(String message) {
        super(message);
    }

    public NonRetryableException(String message, Throwable cause) {
        super(message, cause);
    }
}
