package com.nns.job.system.definition;

import java.util.Map;

/**
 * A named endpoint from connections.yml. {@code config} may hold secret references
 * ({@code {secret: name}}); they are resolved only when a run opens the connection.
 */
public record ConnectionDefinition(String name, String type, String description, Map<String, Object> config) {

    public ConnectionDefinition {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("type is required");
        }
        config = config == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(config));
    }

    /** The YAML form, without the name (which is the map key). */
    record Yaml(String type, String description, Map<String, Object> config) {
    }
}
