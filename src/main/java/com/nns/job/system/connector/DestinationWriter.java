package com.nns.job.system.connector;

import java.util.List;
import java.util.Map;

/** Writes one run's rows, batch by batch. Not shared between threads. */
public interface DestinationWriter extends AutoCloseable {

    /**
     * Writes one batch, all or nothing. Must be safe to repeat (an upsert, for example): a batch
     * that failed with a retryable error is written again.
     */
    LoadResult write(List<Map<String, Object>> rows) throws Exception;

    @Override
    default void close() throws Exception {
    }
}
