package io.github.sarkarn.kheya.definition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How a source record becomes a destination row.
 *
 * @param mapping       destination column → source path ("address.city") or
 *                      {path, transform (name or list), default}. Without a mapping, records pass
 *                      through unchanged.
 * @param required      destination columns that must not be null; a record missing one is rejected
 * @param hook          name of a RecordHook bean applied to each mapped row
 * @param recordKeyPath source path that identifies a record in logs and errors (default "id")
 */
public record TransformDefinition(Map<String, Object> mapping, List<String> required, String hook,
                                  String recordKeyPath) {

    public TransformDefinition {
        mapping = mapping == null ? null : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(mapping));
        required = required == null ? List.of() : List.copyOf(required);
        recordKeyPath = recordKeyPath == null || recordKeyPath.isBlank() ? "id" : recordKeyPath;
    }

    public static TransformDefinition passThrough() {
        return new TransformDefinition(null, null, null, null);
    }
}
