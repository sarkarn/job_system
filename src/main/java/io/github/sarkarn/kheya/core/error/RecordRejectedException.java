package io.github.sarkarn.kheya.core.error;

/**
 * One record is bad (missing a required field, a value that cannot be converted). A task
 * catches it, counts the record as failed and carries on with the rest; the task then ends
 * PARTIAL instead of FAILED. If it escapes a task anyway, the task fails without retries,
 * because retrying would reject the same record again.
 */
public class RecordRejectedException extends RuntimeException {

    private final String recordKey;

    public RecordRejectedException(String recordKey, String message) {
        this(recordKey, message, null);
    }

    public RecordRejectedException(String recordKey, String message, Throwable cause) {
        super(message, cause);
        this.recordKey = recordKey;
    }

    /** Identifies the rejected record (its key or position), or {@code null} if unknown. */
    public String getRecordKey() {
        return recordKey;
    }
}
