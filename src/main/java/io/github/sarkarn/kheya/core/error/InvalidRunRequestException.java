package io.github.sarkarn.kheya.core.error;

/** The run was asked for with options the job does not support, or with invalid values. The API answers 400. */
public class InvalidRunRequestException extends RuntimeException {

    public InvalidRunRequestException(String message) {
        super(message);
    }
}
