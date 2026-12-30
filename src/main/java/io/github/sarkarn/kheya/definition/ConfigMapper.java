package io.github.sarkarn.kheya.definition;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Converts parsed JSON (maps and lists) into typed config records. Strict: an unknown key is an
 * error, so a misspelt setting fails at startup instead of being ignored. Errors become
 * IllegalArgumentExceptions that name the field ("pagination.pageParam: ...").
 */
public final class ConfigMapper {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private ConfigMapper() {
    }

    public static <T> T convert(Object raw, Class<T> type) {
        try {
            return MAPPER.convertValue(raw, type);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(describe(ex), ex);
        }
    }

    public static JsonMapper mapper() {
        return MAPPER;
    }

    private static String describe(JacksonException ex) {
        String path = path(ex.getPath());
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        // Validation in a record's constructor surfaces as the root cause; Jackson's own wording otherwise.
        String message = root instanceof IllegalArgumentException && root != ex
                ? root.getMessage()
                : ex.getOriginalMessage();
        return path.isEmpty() ? message : path + ": " + message;
    }

    private static String path(List<JacksonException.Reference> references) {
        return references.stream()
                .map(ref -> ref.getPropertyName() != null ? ref.getPropertyName() : "[" + ref.getIndex() + "]")
                .collect(Collectors.joining(".")).replace(".[", "[");
    }
}
