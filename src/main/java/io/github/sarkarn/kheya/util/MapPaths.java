package io.github.sarkarn.kheya.util;

import java.util.List;
import java.util.Map;

/** Reads values out of nested maps and lists by dot path: "address.city", "items.0.sku". */
public final class MapPaths {

    private MapPaths() {
    }

    /** The value at {@code path}, or {@code null} if any step is missing. An empty path returns the root. */
    public static Object get(Object root, String path) {
        if (path == null || path.isEmpty()) {
            return root;
        }
        Object current = root;
        for (String step : path.split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(step);
            } else if (current instanceof List<?> list && isIndex(step)) {
                int index = Integer.parseInt(step);
                current = index < list.size() ? list.get(index) : null;
            } else {
                return null;
            }
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private static boolean isIndex(String step) {
        return !step.isEmpty() && step.length() < 10 && step.chars().allMatch(Character::isDigit);
    }
}
