package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.definition.ConfigMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** A run's parameters as stored on JOB_INSTANCE.parameters: a JSON object. */
public final class RunParameters {

    private RunParameters() {
    }

    /** The parameters stored on a run; empty for none. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> read(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return ConfigMapper.mapper().readValue(json, LinkedHashMap.class);
    }

    /** JSON to store; null for none. */
    public static String write(Map<String, Object> parameters) {
        return parameters == null || parameters.isEmpty() ? null : ConfigMapper.mapper().writeValueAsString(parameters);
    }
}
