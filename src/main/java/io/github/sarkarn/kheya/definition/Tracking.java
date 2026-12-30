package io.github.sarkarn.kheya.definition;

import java.util.Set;

/**
 * What a run writes to JOB_WRITE_LOG. Failed records are always written.
 *
 * <pre>
 * tracking:
 *   writeLogScope: batch     # none | batch (default): one row per batch written | record: one row per record
 *   logPayloads: false       # store each logged record's source data; off by default (it may hold personal data)
 * </pre>
 */
public record Tracking(String writeLogScope, Boolean logPayloads) {

    public static final String NONE = "none";
    public static final String BATCH = "batch";
    public static final String RECORD = "record";

    public Tracking {
        writeLogScope = writeLogScope == null ? BATCH : writeLogScope;
        if (!Set.of(NONE, BATCH, RECORD).contains(writeLogScope)) {
            throw new IllegalArgumentException("tracking.writeLogScope must be none, batch or record; was '"
                    + writeLogScope + "'");
        }
        logPayloads = logPayloads != null && logPayloads;
    }

    public static Tracking defaults() {
        return new Tracking(null, null);
    }
}
