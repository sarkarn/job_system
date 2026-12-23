package com.nns.job.system.connector;

import java.util.List;
import java.util.Map;

/**
 * One page of records read from a source.
 *
 * @param records    the records, as maps (nested maps and lists for nested data)
 * @param nextCursor where the next page starts, or {@code null} if this was the last page.
 *                   Keep it to JSON-friendly values (String, Number) so it can be stored for
 *                   resuming runs (Phase 3).
 */
public record Page(List<Map<String, Object>> records, Object nextCursor) {

    public Page {
        records = List.copyOf(records);
    }
}
