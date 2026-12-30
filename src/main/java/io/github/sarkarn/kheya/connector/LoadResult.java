package io.github.sarkarn.kheya.connector;

import java.util.Map;

/**
 * What a destination did with one batch.
 *
 * @param loaded   rows written
 * @param failures rows the destination refused because of their data: index in the batch to the
 *                 reason. Every other row was written.
 */
public record LoadResult(long loaded, Map<Integer, String> failures) {

    public LoadResult {
        failures = failures == null ? Map.of() : Map.copyOf(failures);
    }

    public LoadResult(long loaded) {
        this(loaded, Map.of());
    }
}
