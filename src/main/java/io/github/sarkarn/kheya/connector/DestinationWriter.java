package io.github.sarkarn.kheya.connector;

import java.util.List;
import java.util.Map;

/** Writes one run's rows, batch by batch. Not shared between threads. */
public interface DestinationWriter extends AutoCloseable {

    /**
     * Writes one batch. Rows refused because of their own data (a constraint, a bad value) are
     * reported in {@link LoadResult#failures()} and the other rows are written. Any other
     * problem is thrown, and then nothing of the batch may be left written.
     *
     * <p>Must be safe to repeat (an upsert, for example): a batch that failed with a retryable
     * error is written again, and a resumed run writes its last page again.
     */
    LoadResult write(List<Map<String, Object>> rows) throws Exception;

    @Override
    default void close() throws Exception {
    }
}
