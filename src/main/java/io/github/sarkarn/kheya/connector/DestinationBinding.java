package io.github.sarkarn.kheya.connector;

import io.github.sarkarn.kheya.definition.ConnectionDefinition;

import java.util.Map;

/** A job's destination: the connector, the connection and the already-parsed options. */
public record DestinationBinding<O>(DestinationConnector<O> connector, ConnectionDefinition connection, O options) {

    public static <O> DestinationBinding<O> bind(DestinationConnector<O> connector, ConnectionDefinition connection,
                                                 Map<String, Object> rawOptions) {
        return new DestinationBinding<>(connector, connection, connector.parseOptions(rawOptions));
    }

    public DestinationWriter open(Map<String, Object> resolvedConfig) throws Exception {
        return connector.open(connection.name(), resolvedConfig, options);
    }
}
