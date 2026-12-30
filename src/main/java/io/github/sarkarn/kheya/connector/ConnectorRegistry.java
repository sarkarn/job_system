package io.github.sarkarn.kheya.connector;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * All connector beans, by connection type. Adding a connector means writing a bean that
 * implements SourceConnector and/or DestinationConnector; nothing else changes.
 */
@Component
public class ConnectorRegistry {

    private final Map<String, SourceConnector<?>> sources;
    private final Map<String, DestinationConnector<?>> destinations;

    public ConnectorRegistry(List<SourceConnector<?>> sources, List<DestinationConnector<?>> destinations) {
        this.sources = index(sources, SourceConnector::type, "source");
        this.destinations = index(destinations, DestinationConnector::type, "destination");
    }

    public SourceConnector<?> source(String type) {
        SourceConnector<?> connector = sources.get(type);
        if (connector == null) {
            throw new IllegalArgumentException("no source connector for connection type '" + type
                    + "' (available: " + sources.keySet() + ")");
        }
        return connector;
    }

    public DestinationConnector<?> destination(String type) {
        DestinationConnector<?> connector = destinations.get(type);
        if (connector == null) {
            throw new IllegalArgumentException("no destination connector for connection type '" + type
                    + "' (available: " + destinations.keySet() + ")");
        }
        return connector;
    }

    public Set<String> sourceTypes() {
        return sources.keySet();
    }

    public Set<String> destinationTypes() {
        return destinations.keySet();
    }

    private static <C> Map<String, C> index(List<C> connectors, java.util.function.Function<C, String> type,
                                            String kind) {
        Map<String, C> byType = new TreeMap<>();
        for (C connector : connectors) {
            C previous = byType.put(type.apply(connector), connector);
            if (previous != null) {
                throw new IllegalStateException("Two " + kind + " connectors have type '" + type.apply(connector)
                        + "': " + previous.getClass().getName() + " and " + connector.getClass().getName());
            }
        }
        return Map.copyOf(byType);
    }
}
