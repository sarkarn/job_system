package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.definition.ConfigMapper;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A run's outputs: a small JSON object of results, such as counts and dates, stored on the run
 * ({@code JOB_INSTANCE.outputs}), shown by {@code GET /api/v1/runs/{id}} and passed on by chains as
 * {@code {{upstream.key}}}. At most {@value #MAX_KEYS} keys and {@value #MAX_BYTES} bytes of JSON;
 * values are strings, numbers or booleans. Outputs are not for record data. Thread-safe: a run's
 * tasks share one.
 */
public final class RunOutputs {

    public static final int MAX_KEYS = 50;
    public static final int MAX_BYTES = 4096;
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");

    private final Map<String, Object> values = new LinkedHashMap<>();

    /**
     * Sets an output; a second call with the same key replaces the value.
     *
     * @throws IllegalArgumentException if the key is not a name, the value is not a string, number
     *                                  or boolean, or the outputs would grow past their limits
     */
    public synchronized void put(String key, Object value) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Run output key '" + key + "' is not a name (a letter, then up to 63"
                    + " letters, digits or _)");
        }
        if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) {
            throw new IllegalArgumentException("Run output '" + key + "' must be a string, number or boolean, was "
                    + (value == null ? "null" : value.getClass().getSimpleName()));
        }
        if (!values.containsKey(key) && values.size() >= MAX_KEYS) {
            throw new IllegalArgumentException("A run has at most " + MAX_KEYS + " outputs; '" + key + "' is one more");
        }
        Object previous = values.put(key, value);
        int size = toJson().getBytes(StandardCharsets.UTF_8).length;
        if (size > MAX_BYTES) {
            if (previous == null) {
                values.remove(key);
            } else {
                values.put(key, previous);
            }
            throw new IllegalArgumentException("A run's outputs are at most " + MAX_BYTES + " bytes of JSON; output '"
                    + key + "' would make them " + size);
        }
    }

    /** A copy of the outputs, in the order they were first set. */
    public synchronized Map<String, Object> values() {
        return new LinkedHashMap<>(values);
    }

    /** The outputs as JSON to store; null for none. */
    public synchronized String toJson() {
        return values.isEmpty() ? null : ConfigMapper.mapper().writeValueAsString(values);
    }

    /** The outputs stored on a run; empty for none. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> read(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return ConfigMapper.mapper().readValue(json, LinkedHashMap.class);
    }
}
