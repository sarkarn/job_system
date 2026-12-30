package io.github.sarkarn.kheya.definition;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A job's {@code source} or {@code destination}: which connection to use, plus options that only
 * the connector for that connection's type understands (it checks them itself).
 */
public record EndpointDefinition(String connectionRef, Map<String, Object> options) {

    public EndpointDefinition {
        if (connectionRef == null || connectionRef.isBlank()) {
            throw new IllegalArgumentException("connectionRef is required");
        }
        options = Map.copyOf(options);
    }

    /** Written back in the shape it is read from: connectionRef next to the options. */
    @JsonValue
    Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("connectionRef", connectionRef);
        map.putAll(options);
        return map;
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static EndpointDefinition fromMap(Map<String, Object> raw) {
        Map<String, Object> options = new LinkedHashMap<>(raw);
        Object ref = options.remove("connectionRef");
        if (ref != null && !(ref instanceof String)) {
            throw new IllegalArgumentException("connectionRef must be a string");
        }
        options.values().removeIf(java.util.Objects::isNull);
        return new EndpointDefinition((String) ref, options);
    }
}
