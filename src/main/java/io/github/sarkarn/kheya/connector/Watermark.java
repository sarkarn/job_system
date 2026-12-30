package io.github.sarkarn.kheya.connector;

/**
 * Where an incremental run starts: the source should return only records whose {@code field}
 * is greater than {@code value}.
 *
 * @param field source field (a column for database sources, a dot path in the record otherwise)
 * @param value the previous run's watermark, the job's {@code incremental.initial}, or an override
 */
public record Watermark(String field, WatermarkType type, String value) {

    public Watermark {
        if (field == null || type == null || value == null) {
            throw new IllegalArgumentException("field, type and value are required");
        }
    }
}
