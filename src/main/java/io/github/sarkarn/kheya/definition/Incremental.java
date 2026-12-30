package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.connector.WatermarkType;

/**
 * Makes a job incremental: each run reads only records changed since the last run.
 *
 * <pre>
 * incremental:
 *   field: updated_at                  # source field holding the change time (or version number)
 *   type: timestamp                    # timestamp (default) | number | string
 *   initial: "2000-01-01T00:00:00Z"    # where the first run starts
 * </pre>
 *
 * A REST source uses the watermark through {@code {{watermark}}} in its params, headers or body;
 * a Postgres source filters on the column itself.
 */
public record Incremental(String field, String type, String initial) {

    public Incremental {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("incremental.field is required");
        }
        type = type == null ? "timestamp" : type;
        WatermarkType watermarkType = WatermarkType.of(type);
        if (initial == null || initial.isBlank()) {
            throw new IllegalArgumentException("incremental.initial is required");
        }
        watermarkType.parse(initial, "incremental.initial");
    }

    public WatermarkType watermarkType() {
        return WatermarkType.of(type);
    }
}
