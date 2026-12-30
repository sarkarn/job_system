package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.core.error.RecordRejectedException;
import io.github.sarkarn.kheya.definition.TransformDefinition;
import io.github.sarkarn.kheya.util.MapPaths;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Turns a source record into a destination row: mapping (path → transforms → default), then the
 * hook, then the required-field check. Built once per job; checks the mapping when built, so
 * mistakes fail at startup.
 */
public final class RecordTransformer {

    private static final Set<String> SPEC_KEYS = Set.of("path", "transform", "default");

    private record Field(String column, String path, List<UnaryOperator<Object>> transforms, Object defaultValue) {
    }

    private final List<Field> fields; // null = pass records through unchanged
    private final List<String> required;
    private final RecordHook hook;
    private final String recordKeyPath;

    /** @throws IllegalArgumentException naming the mapping entry that is wrong */
    public RecordTransformer(TransformDefinition definition, RecordHook hook) {
        this.fields = definition.mapping() == null ? null : parse(definition.mapping());
        this.required = definition.required();
        this.hook = hook;
        this.recordKeyPath = definition.recordKeyPath();
        if (fields != null) {
            Set<String> columns = new java.util.HashSet<>();
            fields.forEach(field -> columns.add(field.column()));
            for (String column : required) {
                if (!columns.contains(column) && hook == null) {
                    throw new IllegalArgumentException("transform.required: '" + column + "' is not in the mapping");
                }
            }
        }
    }

    /**
     * @return the row, or {@code null} if the hook skipped the record
     * @throws RecordRejectedException if a value can't be converted or a required column is null
     */
    public Map<String, Object> apply(Map<String, Object> source) {
        Map<String, Object> row;
        if (fields == null) {
            row = new LinkedHashMap<>(source);
        } else {
            row = new LinkedHashMap<>();
            for (Field field : fields) {
                row.put(field.column(), value(field, source));
            }
        }
        if (hook != null) {
            row = hook.apply(row, java.util.Collections.unmodifiableMap(source));
            if (row == null) {
                return null;
            }
        }
        for (String column : required) {
            if (row.get(column) == null) {
                throw new RecordRejectedException(recordKey(source), "required field '" + column + "' is missing");
            }
        }
        return row;
    }

    /** The value that identifies a record in logs and errors, or null. */
    public String recordKey(Map<String, Object> source) {
        Object key = MapPaths.get(source, recordKeyPath);
        return key == null ? null : String.valueOf(key);
    }

    private Object value(Field field, Map<String, Object> source) {
        Object value = MapPaths.get(source, field.path());
        try {
            for (UnaryOperator<Object> transform : field.transforms()) {
                if (value == null) {
                    break;
                }
                value = transform.apply(value);
            }
        } catch (IllegalArgumentException ex) {
            throw new RecordRejectedException(recordKey(source), field.column() + ": " + ex.getMessage(), ex);
        }
        return value == null ? field.defaultValue() : value;
    }

    private static List<Field> parse(Map<String, Object> mapping) {
        List<Field> fields = new ArrayList<>();
        mapping.forEach((column, spec) -> {
            String where = "transform.mapping." + column;
            if (spec instanceof String path) {
                fields.add(new Field(column, path, List.of(), null));
            } else if (spec instanceof Map<?, ?> map) {
                for (Object key : map.keySet()) {
                    if (!SPEC_KEYS.contains(key)) {
                        throw new IllegalArgumentException(where + ": unknown key '" + key + "' (allowed: path, transform, default)");
                    }
                }
                if (!(map.get("path") instanceof String path) || path.isBlank()) {
                    throw new IllegalArgumentException(where + ": path is required");
                }
                fields.add(new Field(column, path, transforms(map.get("transform"), where), map.get("default")));
            } else {
                throw new IllegalArgumentException(where + ": must be a source path or {path, transform, default}");
            }
        });
        return List.copyOf(fields);
    }

    private static List<UnaryOperator<Object>> transforms(Object spec, String where) {
        List<String> names;
        if (spec == null) {
            names = List.of();
        } else if (spec instanceof String name) {
            names = List.of(name);
        } else if (spec instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
            names = list.stream().map(String.class::cast).toList();
        } else {
            throw new IllegalArgumentException(where + ".transform: must be a name or a list of names");
        }
        try {
            return names.stream().map(Transforms::get).toList();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(where + ".transform: " + ex.getMessage());
        }
    }
}
