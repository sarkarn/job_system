package io.github.sarkarn.kheya.definition;

import java.util.LinkedHashMap;
import java.util.Map;

/** Merges config maps: nested maps merge key by key; anything else (lists included) is replaced. */
final class DeepMerge {

    private DeepMerge() {
    }

    /** Returns a new map: {@code base} with {@code override} laid over it. Neither input is changed. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> merge(Map<String, Object> base, Map<String, Object> override) {
        Map<String, Object> result = copy(base);
        if (override == null) {
            return result;
        }
        override.forEach((key, value) -> {
            Object existing = result.get(key);
            if (existing instanceof Map && value instanceof Map) {
                result.put(key, merge((Map<String, Object>) existing, (Map<String, Object>) value));
            } else {
                result.put(key, deepCopy(value));
            }
        });
        return result;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> copy(Map<String, Object> map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (map != null) {
            map.forEach((key, value) -> copy.put(key, deepCopy(value)));
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> map) {
            return copy((Map<String, Object>) map);
        }
        if (value instanceof java.util.List<?> list) {
            return list.stream().map(DeepMerge::deepCopy).collect(java.util.stream.Collectors.toList());
        }
        return value;
    }
}
