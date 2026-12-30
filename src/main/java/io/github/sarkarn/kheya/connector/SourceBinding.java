package io.github.sarkarn.kheya.connector;

import io.github.sarkarn.kheya.definition.ConnectionDefinition;

import java.util.Map;

/** A job's source: the connector, the connection and the already-parsed options. */
public record SourceBinding<O>(SourceConnector<O> connector, ConnectionDefinition connection, O options) {

    public static <O> SourceBinding<O> bind(SourceConnector<O> connector, ConnectionDefinition connection,
                                            Map<String, Object> rawOptions) {
        return new SourceBinding<>(connector, connection, connector.parseOptions(rawOptions));
    }

    public SourceReader open(Map<String, Object> resolvedConfig, Watermark watermark) throws Exception {
        return connector.open(connection.name(), resolvedConfig, options, watermark);
    }

    /** See {@link SourceConnector#checkIncremental}. */
    public void checkIncremental(String field) {
        connector.checkIncremental(options, field);
    }
}
