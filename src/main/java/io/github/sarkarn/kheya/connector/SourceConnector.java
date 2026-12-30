package io.github.sarkarn.kheya.connector;

import java.util.Map;

/**
 * Reads from one kind of system (a REST API, a database...). Implementations are Spring beans;
 * {@link #type()} is the {@code type} of a connection in connections.json.
 *
 * <p>Errors: throw {@code RetryableException} for failures that may pass (timeouts, 429, 5xx,
 * lost connections) and {@code NonRetryableException} for ones that won't (4xx, bad settings).
 *
 * @param <O> the typed form of a job's {@code source} options
 */
public interface SourceConnector<O> {

    String type();

    /**
     * Checks and converts a job's source options when job definitions are loaded, so mistakes
     * fail at startup. Throw {@code IllegalArgumentException} naming the field that is wrong.
     */
    O parseOptions(Map<String, Object> options);

    /**
     * Checks at load time that this source can read incrementally on {@code field}, with these
     * options. Throw {@code IllegalArgumentException} if not. By default every field is accepted.
     */
    default void checkIncremental(O options, String field) {
    }

    /**
     * Opens a reader for one run.
     *
     * @param connectionName name of the connection, for messages and rate limiting
     * @param config         the connection's config, with secrets already resolved
     * @param watermark      for an incremental job, where to start: return only records whose
     *                       field is greater than its value. {@code null} for other jobs.
     */
    SourceReader open(String connectionName, Map<String, Object> config, O options, Watermark watermark)
            throws Exception;

    /** Opens a reader that reads everything. */
    default SourceReader open(String connectionName, Map<String, Object> config, O options) throws Exception {
        return open(connectionName, config, options, null);
    }
}
