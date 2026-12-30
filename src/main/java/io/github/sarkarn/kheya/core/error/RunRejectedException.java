package io.github.sarkarn.kheya.core.error;

/** Too many runs are already waiting to start. The API answers 503. */
public class RunRejectedException extends RuntimeException {

    public RunRejectedException(String message) {
        super(message);
    }
}
