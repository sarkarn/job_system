package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.breaker.CircuitBreakerOverride;

import java.util.Map;

/**
 * A named endpoint from connections.json. {@code config} may hold secret references
 * ({@code {secret: name}}); they are resolved only when a run opens the connection.
 *
 * @param circuitBreaker this connection's circuit breaker settings, over kheya.circuit-breaker.*; may be null
 */
public record ConnectionDefinition(String name, String type, String description, Map<String, Object> config,
                                   CircuitBreakerOverride circuitBreaker) {

    public ConnectionDefinition(String name, String type, String description, Map<String, Object> config) {
        this(name, type, description, config, null);
    }

    public ConnectionDefinition {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("type is required");
        }
        config = config == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(config));
    }

    /** The form in connections.json, without the name (which is the map key). */
    record Json(String type, String description, Map<String, Object> config, CircuitBreakerOverride circuitBreaker) {
    }
}
