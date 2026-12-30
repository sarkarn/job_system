package io.github.sarkarn.kheya.connector;

import java.util.List;
import java.util.Map;

/**
 * One page of records read from a source.
 *
 * @param records    the records, as maps (nested maps and lists for nested data)
 * @param nextCursor where the next page starts, or {@code null} if this was the last page.
 *                   Keep it to JSON-friendly values (String, Number) so it can be stored for
 *                   resuming runs (Phase 3).
 * @param progress   how far through the source this page is, 0 to 1, when the source can tell
 *                   (pages out of a total, files out of those found); {@code null} otherwise
 * @param progressMessage what {@code progress} counts, such as "page 3 of 10"
 */
public record Page(List<Map<String, Object>> records, Object nextCursor, Double progress, String progressMessage) {

    public Page {
        records = List.copyOf(records);
    }

    public Page(List<Map<String, Object>> records, Object nextCursor) {
        this(records, nextCursor, null, null);
    }
}
