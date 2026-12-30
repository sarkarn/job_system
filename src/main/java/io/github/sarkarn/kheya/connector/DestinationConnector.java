package io.github.sarkarn.kheya.connector;

import java.util.Map;

/**
 * Writes to one kind of system. Implementations are Spring beans; {@link #type()} is the
 * {@code type} of a connection in connections.json. Error classes as for {@link SourceConnector}.
 *
 * @param <O> the typed form of a job's {@code destination} options
 */
public interface DestinationConnector<O> {

    String type();

    /** Checks and converts a job's destination options when job definitions are loaded. */
    O parseOptions(Map<String, Object> options);

    /** Opens a writer for one run; {@code config} has secrets already resolved. */
    DestinationWriter open(String connectionName, Map<String, Object> config, O options) throws Exception;
}
